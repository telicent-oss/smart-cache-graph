package io.telicent.explain;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import io.telicent.core.auth.UserAttributes;
import io.telicent.jena.abac.AttributeValueSet;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;

/**
 * A request to explain what a user can see of some items
 *
 * @param username   User to explain access for, not the user making the request
 * @param uris       URIs of the items
 * @param attributes Attributes to evaluate with in place of those Graph knows for the user, {@code null} if not given
 */
public record ExplainRequest(String username, List<String> uris, AttributeValueSet attributes) {

    /**
     * Most URIs that may be asked about at once
     */
    public static final int MAX_URIS = 100;

    /**
     * Parses a request body
     *
     * @param input Request body
     * @return Request
     * @throws IOException              If the body can't be read or isn't JSON
     * @throws IllegalArgumentException If the body isn't a valid request
     */
    public static ExplainRequest parse(InputStream input) throws IOException {
        final JsonNode root = OBJECT_MAPPER.readTree(input);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object");
        }
        final JsonNode username = root.path("username");
        if (!username.isTextual() || StringUtils.isBlank(username.asText())) {
            throw new IllegalArgumentException("'username' is required");
        }
        if (root.has("uri") == root.has("uris")) {
            throw new IllegalArgumentException("Exactly one of 'uri' or 'uris' is required");
        }
        final Set<String> uris = new LinkedHashSet<>();
        if (root.has("uri")) {
            addUri(root.get("uri"), uris);
        } else {
            if (!root.get("uris").isArray()) {
                throw new IllegalArgumentException("'uris' must be an array");
            }
            root.get("uris").forEach(u -> addUri(u, uris));
        }
        if (uris.isEmpty() || uris.size() > MAX_URIS) {
            throw new IllegalArgumentException("Between 1 and " + MAX_URIS + " URIs are required");
        }
        return new ExplainRequest(username.asText(), List.copyOf(uris), parseAttributes(root.get("attributes")));
    }

    private static void addUri(JsonNode uri, Set<String> uris) {
        if (!uri.isTextual() || StringUtils.isBlank(uri.asText())) {
            throw new IllegalArgumentException("URIs must be non-blank strings");
        }
        uris.add(uri.asText());
    }

    private static AttributeValueSet parseAttributes(JsonNode attributes) {
        if (attributes == null || attributes.isNull()) {
            return null;
        }
        if (!attributes.isObject()) {
            throw new IllegalArgumentException("'attributes' must be an object, as returned by /userinfo");
        }
        if (containsNull(attributes)) {
            throw new IllegalArgumentException("'attributes' must not contain nulls");
        }
        return UserAttributes.toAttributeValueSet(OBJECT_MAPPER.convertValue(attributes, new TypeReference<>() {
        }));
    }

    private static boolean containsNull(JsonNode node) {
        if (node.isNull()) {
            return true;
        }
        for (JsonNode child : node) {
            if (containsNull(child)) {
                return true;
            }
        }
        return false;
    }
}
