package io.telicent.core.auth;

import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.attributes.AttributeValue;
import io.telicent.jena.abac.attributes.ValueTerm;
import io.telicent.jena.abac.core.AttributesStoreAuthServer;
import io.telicent.servlet.auth.jwt.JwtServletConstants;
import io.telicent.smart.caches.configuration.auth.UserInfo;
import io.telicent.smart.caches.configuration.auth.UserInfoLookup;
import io.telicent.smart.caches.configuration.auth.UserInfoLookupException;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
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
            HttpServletRequest httpRequest = (HttpServletRequest) request;
            // Local stores still resolve attributes by username. Auth Server stores (including cached ones)
            // consume the attributes attached to this request by RDF-ABAC 4.2.8.
            request.setAttribute(ATTR_ABAC_USERNAME, httpRequest.getRemoteUser());

            try {
                // Obtain the actual User Info, convert the attributes to an RDF-ABAC AttributeValueSet and make those
                // available later
                UserInfo userInfo = this.userInfoLookup.lookup(jwt);
                request.setAttribute(UserInfo.class.getCanonicalName(), userInfo);
                request.setAttribute(AttributesStoreAuthServer.ATTR_ABAC_ATTRIBUTES,
                                     toAttributeValueSet(userInfo.getAttributes()));
            } catch (UserInfoLookupException e) {
                LOGGER.warn("Failed to obtain User Info", e);

                // An explicit empty set prevents RDF-ABAC falling back to cached attributes after lookup failure.
                request.setAttribute(AttributesStoreAuthServer.ATTR_ABAC_ATTRIBUTES, AttributeValueSet.EMPTY);
            }
        }

        chain.doFilter(request, response);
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
