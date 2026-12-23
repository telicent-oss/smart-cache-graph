package io.telicent.explain;

import io.telicent.jena.abac.AE;
import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.Hierarchy;
import io.telicent.jena.abac.attributes.AttributeExpr;
import io.telicent.jena.abac.core.CxtABAC;
import org.apache.jena.sparql.core.DatasetGraphZero;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestLabelExplainer {

    private static final Hierarchy CLEARANCE = Hierarchy.create("clearance", "O", "OS", "S", "TS");

    private static CxtABAC user(String attributes) {
        return CxtABAC.context(AttributeValueSet.of(AE.parseAttrValueList(attributes)),
                               a -> a.name().equals("clearance") ? CLEARANCE : null, DatasetGraphZero.create());
    }

    private static List<Unmet> explain(String label, String attributes) {
        return LabelExplainer.explain(AE.parseExpr(label), user(attributes));
    }

    private static Unmet.Condition only(List<Unmet> unmet) {
        assertEquals(1, unmet.size(), unmet.toString());
        return assertInstanceOf(Unmet.Condition.class, unmet.getFirst());
    }

    @Test
    public void givenHigherClearance_whenExplaining_thenNothingUnmet() {
        assertEquals(List.of(), explain("clearance=OS", "clearance=S"));
    }

    @Test
    public void givenLowerClearance_whenExplaining_thenHierarchyExplained() {
        Unmet.Condition unmet = only(explain("clearance=S", "clearance=OS"));
        assertEquals(List.of("OS"), unmet.has());
        assertTrue(unmet.why().contains("O < OS < S < TS"), unmet.why());
    }

    @Test
    public void givenLabelValueOutsideHierarchy_whenExplaining_thenSaysSo() {
        assertTrue(only(explain("clearance=SECRET", "clearance=TS")).why().contains("not a level"));
    }

    @Test
    public void givenMissingAttribute_whenExplaining_thenSaysSo() {
        Unmet.Condition unmet = only(explain("nationality=GBR", "clearance=S"));
        assertEquals(List.of(), unmet.has());
        assertEquals("User has no 'nationality' attribute", unmet.why());
    }

    @Test
    public void givenAnd_whenBothSidesFail_thenBothReported() {
        // Enforcement stops at the first failure, an explanation must not
        assertEquals(2, explain("clearance=S & nationality=GBR", "clearance=O, nationality=FRA").size());
    }

    @Test
    public void givenAnd_whenOneSideFails_thenOnlyThatReported() {
        assertTrue(only(explain("clearance=S & nationality=GBR", "clearance=TS, nationality=FRA"))
                           .needs().startsWith("nationality"));
    }

    @Test
    public void givenNestedOr_whenAllFail_thenFlatListOfAlternatives() {
        List<Unmet> unmet = explain("a=1 | (b=2 & c=3) | d=4", "x=1");
        Unmet.AnyOf anyOf = assertInstanceOf(Unmet.AnyOf.class, unmet.getFirst());
        assertEquals(List.of(1, 2, 1), anyOf.alternatives().stream().map(List::size).toList());
    }

    @Test
    public void givenDeny_whenExplaining_thenSaysEveryoneDenied() {
        assertEquals("Label denies access to everyone", only(explain("!", "clearance=TS")).why());
    }

    @Test
    public void givenRandomLabelsAndUsers_whenExplaining_thenAgreesWithEnforcement() {
        Random random = new Random(42);
        int denied = 0;
        for (int i = 0; i < 20_000; i++) {
            AttributeExpr label = AE.parseExpr(randomLabel(random, 4));
            String attributes = "clearance=" + pick(random, "O", "OS", "S", "TS", "other") + ", nationality="
                                + pick(random, "GBR", "FRA") + (random.nextBoolean() ? ", nationality=USA" : "")
                                + (random.nextBoolean() ? ", employee" : "");
            boolean allowed = label.eval(user(attributes)).getBoolean();
            assertEquals(allowed, LabelExplainer.explain(label, user(attributes)).isEmpty(),
                         () -> AE.serialize(label) + " for " + attributes);
            denied += allowed ? 0 : 1;
        }
        // Guard against the random inputs only exercising one outcome
        assertTrue(denied > 2_000 && denied < 18_000, "Denied " + denied);
    }

    private static String randomLabel(Random random, int depth) {
        if (depth == 0 || random.nextInt(3) == 0) {
            return pick(random, "clearance=O", "clearance=S", "clearance=TS", "clearance=bad", "nationality=GBR",
                        "nationality=USA", "nationality != GBR", "employee", "missing", "missing=1");
        }
        return "(" + randomLabel(random, depth - 1) + pick(random, " & ", " | ") + randomLabel(random, depth - 1)
               + ")";
    }

    private static String pick(Random random, String... options) {
        return options[random.nextInt(options.length)];
    }
}
