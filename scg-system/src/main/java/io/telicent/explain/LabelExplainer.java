package io.telicent.explain;

import io.telicent.jena.abac.AE;
import io.telicent.jena.abac.Hierarchy;
import io.telicent.jena.abac.attributes.Attribute;
import io.telicent.jena.abac.attributes.AttributeExpr;
import io.telicent.jena.abac.attributes.Operator;
import io.telicent.jena.abac.attributes.ValueTerm;
import io.telicent.jena.abac.attributes.syntax.AE2_Relation;
import io.telicent.jena.abac.attributes.syntax.AE_And;
import io.telicent.jena.abac.attributes.syntax.AE_Attribute;
import io.telicent.jena.abac.attributes.syntax.AE_Bracketted;
import io.telicent.jena.abac.attributes.syntax.AE_Deny;
import io.telicent.jena.abac.attributes.syntax.AE_Or;
import io.telicent.jena.abac.core.CxtABAC;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Explains why a label expression denies access to a user
 * <p>
 * Every decision is made by calling {@link AttributeExpr#eval(CxtABAC)}, the same evaluation that enforces the labels.
 * This class only walks the expression to find which parts failed, unlike normal evaluation it does not stop at the
 * first failure, so it can't reach a different decision to the one that is enforced.
 * </p>
 * <p>
 * If this goes beyond a prototype it belongs in RDF-ABAC, next to {@code AttrExprEvaluator}, so Search can share it.
 * </p>
 */
public final class LabelExplainer {

    private LabelExplainer() {
    }

    /**
     * Explains what the user is missing to satisfy an expression
     *
     * @param expr Label expression
     * @param cxt  Context holding the user's attributes
     * @return Unmet conditions, empty if, and only if, the expression permits access
     */
    public static List<Unmet> explain(AttributeExpr expr, CxtABAC cxt) {
        if (expr.eval(cxt).getBoolean()) {
            return List.of();
        }
        return switch (expr) {
            case AE_Bracketted bracketted -> explain(bracketted.get(), cxt);
            case AE_And and -> Stream.concat(explain(and.left(), cxt).stream(), explain(and.right(), cxt).stream())
                                     .distinct()
                                     .toList();
            case AE_Or or -> {
                final List<List<Unmet>> alternatives = new ArrayList<>();
                addAlternatives(or, cxt, alternatives);
                yield List.of(new Unmet.AnyOf(alternatives.stream().distinct().toList()));
            }
            case AE2_Relation relation -> List.of(explainRelation(relation, cxt));
            case AE_Attribute attribute -> List.of(
                    new Unmet.Condition(AE.serialize(attribute), valuesOf(attribute.attribute(), cxt),
                                        "User does not have the '" + attribute.name() + "' attribute set to true"));
            case AE_Deny deny -> List.of(
                    new Unmet.Condition(AE.serialize(deny), List.of(), "Label denies access to everyone"));
            default -> List.of(new Unmet.Condition(AE.serialize(expr), List.of(), "Condition is not satisfied"));
        };
    }

    /**
     * Flattens {@code a || b || c}, which parses as nested pairs, into a single list of alternatives
     */
    private static void addAlternatives(AttributeExpr expr, CxtABAC cxt, List<List<Unmet>> alternatives) {
        switch (expr) {
            case AE_Or or -> {
                addAlternatives(or.left(), cxt, alternatives);
                addAlternatives(or.right(), cxt, alternatives);
            }
            case AE_Bracketted bracketted -> addAlternatives(bracketted.get(), cxt, alternatives);
            default -> alternatives.add(explain(expr, cxt));
        }
    }

    private static Unmet explainRelation(AE2_Relation relation, CxtABAC cxt) {
        final String name = relation.attribute().name();
        final String required = relation.value().asString();
        final List<String> has = valuesOf(relation.attribute(), cxt);
        final String why;
        if (has.isEmpty()) {
            why = "User has no '" + name + "' attribute";
        } else if (relation.relation() == Operator.NE) {
            why = "User's only '" + name + "' value is " + required;
        } else {
            why = explainEquals(relation, cxt, name, required, has);
        }
        return new Unmet.Condition(AE.serialize(relation), has, why);
    }

    private static String explainEquals(AE2_Relation relation, CxtABAC cxt, String name, String required,
                                        List<String> has) {
        final String values = String.join(", ", has);
        final Optional<Hierarchy> hierarchy = cxt.hierarchyCache()
                                                 .get(relation.attribute(),
                                                      a -> Optional.ofNullable(cxt.getHierarchy(a)));
        if (hierarchy.isEmpty()) {
            return "User's '" + name + "' values (" + values + ") do not include " + required;
        }
        final String levels = String.join(" < ", hierarchy.get().values().stream().map(ValueTerm::asString).toList());
        if (!hierarchy.get().values().contains(relation.value())) {
            return required + " is not a level in the '" + name + "' hierarchy (" + levels + ")";
        }
        return "User's '" + name + "' values (" + values + ") are below " + required + " in the hierarchy ("
               + levels + "), or not in it";
    }

    private static List<String> valuesOf(Attribute attribute, CxtABAC cxt) {
        final Collection<ValueTerm> values = cxt.getValue(attribute);
        return values == null ? List.of() : values.stream().map(ValueTerm::asString).sorted().toList();
    }
}
