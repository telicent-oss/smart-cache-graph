package io.telicent.core.auth;

import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.attributes.AttributeValue;
import io.telicent.jena.abac.attributes.ValueTerm;
import io.telicent.jena.abac.core.AttributeStoreCache;
import io.telicent.jena.abac.core.AttributesStore;
import io.telicent.jena.abac.core.AttributesStoreAuthServer;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.servlet.auth.jwt.JwtServletConstants;
import io.telicent.smart.caches.configuration.auth.UserInfo;
import io.telicent.smart.caches.configuration.auth.UserInfoLookup;
import io.telicent.smart.caches.configuration.auth.UserInfoLookupException;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.fuseki.servlets.ActionLib;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.*;

/**
 * A request filter that augments authenticated requests with {@link UserInfo} for use by subsequent filters e.g.
 * {@link TelicentAuthorizationFilter}
 */
final class UserInfoFilter implements Filter {
    private static final Logger LOGGER = LoggerFactory.getLogger(UserInfoFilter.class);

    /**
     * Request attribute key under which this filter stores what RDF ABAC should look up the user's attributes by.
     * Compatibility note - ATTR_ABAC_USERNAME has been copied from the UserInfoEnrichmentFilter on RDF ABAC to avoid a direct
     * dependency on RDF ABAC here. A better solution needs to be found for this.
     */
    public static final String ATTR_ABAC_USERNAME = "abac.user";

    private final UserInfoLookup userInfoLookup;

    /**
     * Creates a new filter
     *
     * @param userInfoLookup The {@link UserInfoLookup} to use to obtain User Info for authenticated users
     */
    public UserInfoFilter(UserInfoLookup userInfoLookup) {
        this.userInfoLookup = Objects.requireNonNull(userInfoLookup);
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException,
            ServletException {
        // If this is an authenticated request then augment it with User Info (if available)
        String jwt = (String) request.getAttribute(JwtServletConstants.REQUEST_ATTRIBUTE_RAW_JWT);
        if (StringUtils.isNotBlank(jwt)) {
            // Also deal with the RDF-ABAC integration here, need to set the user so that the RDF-ABAC layer has the
            // username, and user info, if available
            // This is kinda clumsy but for now we're stuck with the API that RDF-ABAC gives us so have to jump through
            // some hoops to make things work properly without creating circular dependencies between Smart Caches Core
            // and RDF-ABAC
            HttpServletRequest httpRequest = (HttpServletRequest) request;
            AttributesStoreAuthServer.addIdAndUserName(jwt, httpRequest.getRemoteUser());
            String attributesKey = attributesKey(httpRequest.getRemoteUser(), jwt);
            // Local attribute stores are defined in terms of usernames so have to be looked up by that. If this is wrong
            // about which a dataset has then no attributes are found, and the request is rejected.
            request.setAttribute(ATTR_ABAC_USERNAME,
                                 usesLocalAttributes(httpRequest) ? httpRequest.getRemoteUser() : attributesKey);

            try {
                // Obtain the actual User Info, convert the attributes to an RDF-ABAC AttributeValueSet and make those
                // available later
                UserInfo userInfo = this.userInfoLookup.lookup(jwt);
                request.setAttribute(UserInfo.class.getCanonicalName(), userInfo);
                AttributesStoreAuthServer.addUserNameAndAttributes(attributesKey,
                        toAttributeValueSet(userInfo.getAttributes()));
            } catch (UserInfoLookupException e) {
                LOGGER.warn("Failed to obtain User Info", e);

                // In the error path forcibly reset the cached attributes to the empty set as otherwise users could get
                // attributes they no longer have
                AttributesStoreAuthServer.addUserNameAndAttributes(attributesKey, AttributeValueSet.EMPTY);
            }
        }

        chain.doFilter(request, response);
    }

    /**
     * Gets what a user's attributes from the Auth Server are held by, which is the token they were obtained with
     * <p>
     * They <strong>MUST NOT</strong> be held by username, as usernames aren't unique so users who share one would be
     * given each other's access. The username is only included so that it still appears in logs.
     * </p>
     *
     * @param username Username
     * @param jwt      Raw JWT
     * @return Key
     */
    private static String attributesKey(String username, String jwt) {
        return username + "#" + DigestUtils.sha256Hex(jwt);
    }

    /**
     * Gets whether a request is for a dataset that has its own attribute store, rather than using the Auth Server
     */
    private static boolean usesLocalAttributes(HttpServletRequest request) {
        ServletContext context = request.getServletContext();
        DataAccessPointRegistry registry = context != null ? DataAccessPointRegistry.get(context) : null;
        if (registry == null) {
            return false;
        }
        String path = ActionLib.actionURI(request);
        return registry.accessPoints()
                       .stream()
                       .filter(dap -> isFor(path, dap.getName()))
                       // Dataset names can contain slashes, so one may be a prefix of another
                       .max(Comparator.comparingInt(dap -> dap.getName().length()))
                       .flatMap(dap -> attributesStore(dap.getDataService().getDataset()))
                       .filter(store -> !isAuthServer(store))
                       .isPresent();
    }

    /**
     * Gets whether an attribute store takes its attributes from the Auth Server, looking through any
     * {@link AttributeStoreCache} around it (used with {@code authz:cache true})
     * <p>
     * TODO Once on RDF-ABAC 4.2.8, use {@code AttributesStore.attributesFromRequest()} instead, which needs no
     * unwrapping, and put the attributes on the request rather than publishing them under a token-derived key.
     * </p>
     */
    static boolean isAuthServer(AttributesStore store) {
        while (store instanceof AttributeStoreCache cache) {
            AttributesStore underlying = underlyingStore(cache);
            if (underlying == null || underlying == store) {
                // Can't tell what it wraps, so it is treated as a local store. Fails closed: the Auth Server
                // attributes are only published under a token-derived key, which a username lookup won't find.
                return false;
            }
            store = underlying;
        }
        return store instanceof AttributesStoreAuthServer;
    }

    /**
     * Gets the store an {@link AttributeStoreCache} wraps. RDF-ABAC 4.2.7 has no accessor for it.
     */
    private static AttributesStore underlyingStore(AttributeStoreCache cache) {
        if (UNDERLYING_STORE == null) {
            return null;
        }
        try {
            return (AttributesStore) UNDERLYING_STORE.get(cache);
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.warn("Unable to find the attribute store behind an attribute store cache", e);
            return null;
        }
    }

    private static final Field UNDERLYING_STORE = underlyingStoreField();

    private static Field underlyingStoreField() {
        try {
            Field field = AttributeStoreCache.class.getDeclaredField("underlyingStore");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.warn("Unable to look behind attribute store caches; datasets using one will use local attributes", e);
            return null;
        }
    }

    /**
     * Gets whether a request path is for the dataset with the given name, including a dataset at the root ({@code /})
     */
    static boolean isFor(String path, String datasetName) {
        String prefix = datasetName.endsWith("/") ? datasetName : datasetName + "/";
        return path.equals(datasetName) || path.startsWith(prefix);
    }

    /**
     * Gets a dataset's ABAC attribute store, looking through any {@link DatasetGraphWrapper} layers around it
     */
    static Optional<AttributesStore> attributesStore(DatasetGraph dataset) {
        while (dataset != null) {
            if (dataset instanceof DatasetGraphABAC abac) {
                return Optional.ofNullable(abac.attributesStore());
            }
            if (!(dataset instanceof DatasetGraphWrapper wrapper)) {
                return Optional.empty();
            }
            dataset = wrapper.getWrapped();
        }
        return Optional.empty();
    }

    /**
     * Converts users raw attributes into RDF-ABAC compatible attributes
     *
     * @param attributes Raw attributes
     * @return RDF-ABAC Attribute Value set
     */
    private AttributeValueSet toAttributeValueSet(Map<String, Object> attributes) {
        List<AttributeValue> attrs = new ArrayList<>();
        convertMapToAttributes(attrs, "", attributes);
        return AttributeValueSet.of(attrs);
    }

    private static void convertMapToAttributes(List<AttributeValue> attrs, String prefix, Map<String, Object> map) {
        if (map == null) return;
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            convertValue(attrs, !prefix.isEmpty() ? prefix + "." + entry.getKey() : entry.getKey(), entry.getValue());
        }
    }

    @SuppressWarnings("unchecked")
    private static void convertValue(List<AttributeValue> attrs, String key, Object value) {
        switch (value) {
            case String strValue -> attrs.add(AttributeValue.of(key, ValueTerm.value(strValue)));
            case Number numberValue -> attrs.add(AttributeValue.of(key, ValueTerm.value(numberValue.toString())));
            case Boolean boolValue -> attrs.add(AttributeValue.of(key, ValueTerm.value(boolValue)));
            case Map<?, ?> map -> {
                Map<String, Object> values = (Map<String, Object>) map;
                convertMapToAttributes(attrs, key, values);
            }
            case Collection<?> collection -> {
                Collection<Object> values = (Collection<Object>) collection;
                for (Object v : values) {
                    convertValue(attrs, key, v);
                }
            }
            default -> LOGGER.warn("Unsupported value type for attribute {} ignored: {}", key, value.getClass());
        }
    }

    // S1181: Last-resort isolation records failure and completes cleanup at this background or lifecycle
    // boundary.
    @SuppressWarnings("java:S1181")
    @Override
    public void destroy() {
        try {
            this.userInfoLookup.close();
        } catch (Throwable t) {
            LOGGER.warn("Failed to close UserInfoLookup", t);
        }
    }
}
