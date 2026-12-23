package io.telicent.explain;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import io.telicent.core.auth.UserAttributes;
import io.telicent.jena.abac.AttributeValueSet;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;

/**
 * Looks up other users with the Auth Server's {@code /users/userinfo} endpoint
 * <p>
 * This is done with the token of the administrator asking, not credentials of our own, so the Auth Server decides
 * whether they may see the user's attributes.
 * </p>
 */
public class UserLookup {

    /**
     * A user
     *
     * @param id         ID
     * @param active     Whether their account is active
     * @param attributes  Attributes
     * @param roles       Roles, {@code null} if not known
     * @param permissions Permissions, {@code null} if not known
     */
    public record User(String id, boolean active, AttributeValueSet attributes, List<String> roles,
                       List<String> permissions) {
    }

    private final String url;
    // Redirects are not followed, which is the default, so the token only ever goes to the configured URL
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /**
     * Creates a new lookup
     *
     * @param url URL of the endpoint
     */
    public UserLookup(String url) {
        this.url = URI.create(url).toString();
    }

    /**
     * Looks up a user
     *
     * @param username    Username
     * @param callerToken Token of the administrator asking
     * @return User
     * @throws UserLookupException If there is no one such user, or they can't be looked up
     */
    public User lookup(String username, String callerToken) throws UserLookupException {
        if (StringUtils.isBlank(callerToken)) {
            throw new UserLookupException("Users can't be looked up without authentication");
        }
        final HttpResponse<String> response;
        try {
            response = this.http.send(HttpRequest.newBuilder(URI.create(
                                                         this.url + "?username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)))
                                                 .timeout(Duration.ofSeconds(10))
                                                 .header("Accept", "application/json")
                                                 .header("Authorization", "Bearer " + callerToken)
                                                 .GET()
                                                 .build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UserLookupException("Interrupted while looking up the user", e);
        } catch (IOException e) {
            throw new UserLookupException("The Auth Server could not be reached", e);
        }
        return switch (response.statusCode()) {
            case 200 -> parse(response.body());
            case 401, 403 -> throw new UserLookupException(
                    "You aren't permitted to look up users, which needs the ADMIN_USER role and users.read permission");
            case 404 -> throw new UserLookupException("The Auth Server has no such user");
            case 409 -> throw new UserLookupException(conflict(response.body()));
            default -> throw new UserLookupException(
                    "The Auth Server responded with status " + response.statusCode());
        };
    }

    private static User parse(String body) throws UserLookupException {
        try {
            final JsonNode user = OBJECT_MAPPER.readTree(body);
            // Anything missing means this isn't the response expected, rather than a user with no attributes
            if (!user.path("sub").isTextual() || !user.path("isActive").isBoolean() || !user.path("attributes")
                                                                                            .isObject()) {
                throw new UserLookupException("The Auth Server's response was not understood");
            }
            return new User(user.get("sub").asText(), user.get("isActive").asBoolean(),
                            UserAttributes.toAttributeValueSet(
                                    OBJECT_MAPPER.convertValue(user.get("attributes"), new TypeReference<>() {
                                    })), strings(user.get("roles")), strings(user.get("permissions")));
        } catch (IOException | RuntimeException e) {
            throw new UserLookupException("The Auth Server's response was not understood", e);
        }
    }

    /**
     * Gets an array of strings, or {@code null} if it is missing or holds anything else, so that it isn't mistaken for
     * the user having none
     */
    private static List<String> strings(JsonNode array) {
        if (array == null || !array.isArray()) {
            return null;
        }
        final List<String> values = new ArrayList<>();
        for (JsonNode value : array) {
            if (!value.isTextual()) {
                return null;
            }
            values.add(value.asText());
        }
        return List.copyOf(values);
    }

    private static String conflict(String body) {
        try {
            final String description = OBJECT_MAPPER.readTree(body).path("error_description").asText();
            if (StringUtils.isNotBlank(description)) {
                return description;
            }
        } catch (IOException e) {
            // Fall through to the generic message
        }
        return "Several users have this username, use an ID instead";
    }
}
