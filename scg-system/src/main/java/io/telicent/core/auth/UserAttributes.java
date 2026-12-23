package io.telicent.core.auth;

import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.attributes.AttributeValue;
import io.telicent.jena.abac.attributes.ValueTerm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Converts the attributes the Auth Server returns into those that security labels are evaluated with. Shared so that
 * explaining access can't interpret a user's attributes differently from the user's own requests.
 */
public final class UserAttributes {
    private static final Logger LOGGER = LoggerFactory.getLogger(UserAttributes.class);

    private UserAttributes() {
    }

    /**
     * Converts users raw attributes into RDF-ABAC compatible attributes
     *
     * @param attributes Raw attributes
     * @return RDF-ABAC Attribute Value set
     */
    public static AttributeValueSet toAttributeValueSet(Map<String, Object> attributes) {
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
}
