package io.telicent.explain;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;

/**
 * Something a label asks for that the user does not have
 */
public sealed interface Unmet {

    /**
     * Converts to JSON for inclusion in a response
     *
     * @return JSON
     */
    ObjectNode toJson();

    /**
     * A single condition of the label that the user fails
     *
     * @param needs Condition, in label syntax
     * @param has   The user's values for the attribute, empty if they don't have the attribute at all
     * @param why   Human-readable reason
     */
    record Condition(String needs, List<String> has, String why) implements Unmet {
        @Override
        public ObjectNode toJson() {
            final ObjectNode node = OBJECT_MAPPER.createObjectNode();
            node.put("needs", this.needs);
            final ArrayNode values = node.putArray("has");
            this.has.forEach(values::add);
            node.put("why", this.why);
            return node;
        }
    }

    /**
     * An OR where the user fails every alternative, satisfying all the entries of any one alternative would be enough
     *
     * @param alternatives What is unmet in each alternative
     */
    record AnyOf(List<List<Unmet>> alternatives) implements Unmet {
        @Override
        public ObjectNode toJson() {
            final ObjectNode node = OBJECT_MAPPER.createObjectNode();
            final ArrayNode options = node.putArray("anyOf");
            for (List<Unmet> alternative : this.alternatives) {
                final ArrayNode option = options.addArray();
                alternative.forEach(u -> option.add(u.toJson()));
            }
            return node;
        }
    }
}
