package io.telicent.explain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.core.FMod_DistributionLifecycle;
import io.telicent.core.auth.UserAuthorization;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.AE;
import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.SysABAC;
import io.telicent.jena.abac.attributes.AttributeExpr;
import io.telicent.jena.abac.attributes.ValueTerm;
import io.telicent.jena.abac.core.CxtABAC;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.security.data.distribution.DistributionLifecycleStateFile;
import io.telicent.smart.cache.security.data.plugins.rdf.abac.distribution.DistributionLifecycleDatasetFilterProvider;
import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.system.Txn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;

/**
 * Explains how much of some items a user can see in a dataset, and what is stopping them seeing the rest
 * <p>
 * Whether a triple is visible is always decided by asking the same filtered view of the dataset that the user's own
 * queries run against. The label and distribution checks here only explain that decision. If they can't account for a
 * hidden triple it is reported as {@link Reason#UNEXPLAINED} rather than guessed at.
 * </p>
 * <p>
 * An item is the triples that have its URI as their subject. Results hold counts and labels, never the hidden
 * predicates or objects.
 * </p>
 */
public class ExplainService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ExplainService.class);

    /**
     * Most triples examined per item, so that a very large item can't tie up the server
     */
    static final int MAX_TRIPLES = 10_000;

    /**
     * How much of an item the user can see
     */
    enum Verdict {
        /** User can see all of it */
        VISIBLE,
        /** User can see some of it */
        PARTIAL,
        /** User can see none of it */
        HIDDEN,
        /** Dataset has no triples about it */
        NOT_FOUND,
        /** Can't be determined */
        UNKNOWN
    }

    /**
     * Outcome of a check that applies to the whole dataset
     */
    enum Outcome {
        /** Passed */
        ALLOWED,
        /** Failed, so the user can't query the dataset at all */
        DENIED,
        /** Not checked when the user queries, so can't stop them */
        NOT_ENFORCED,
        /** Couldn't be checked, so whether the user can query the dataset at all isn't known */
        NOT_EVALUATED
    }

    /**
     * What an item's {@code access} is when the checks that apply to the whole dataset decide it, rather than the
     * item's visibility
     */
    enum Access {
        /** User can't query the dataset at all */
        DENIED,
        /** A check couldn't be made, so it isn't known whether the user can query the dataset at all */
        NOT_DETERMINED,
        /**
         * A label on the item can't be evaluated, which makes the user's queries for it fail with an error, rather than
         * return the part they can see
         */
        FAILED
    }

    /**
     * What the attributes used are, which may differ from those a past request was decided with
     */
    enum Basis {
        /** The user's account as it is now */
        CURRENT_ACCOUNT,
        /** From the dataset's own attribute store, as it is now */
        DATASET_STORE,
        /** Supplied with the request, so the result is hypothetical */
        SUPPLIED,
        /** None were available */
        NONE
    }

    /**
     * Why something is hidden
     */
    enum Reason {
        /** The distribution holding the data is not active */
        DISTRIBUTION_NOT_ACTIVE,
        /**
         * In the dataset's own default graph, which queries don't see when they are routed to the union of the named
         * graphs ({@code ROUTE_TO_NAMED_GRAPHS})
         */
        DEFAULT_GRAPH_NOT_QUERIED,
        /** User doesn't satisfy the security label */
        LABEL_DENIED,
        /** Label can't be parsed or evaluated */
        LABEL_INVALID,
        /** User doesn't have the attributes the dataset requires */
        DATASET_DENIED,
        /** The dataset's own attribute store doesn't know the user, so refuses all their requests */
        USER_UNKNOWN_TO_DATASET,
        /** User's account is not active, so they can't use the system at all */
        USER_INACTIVE,
        /** The user's attributes couldn't be found out */
        USER_ATTRIBUTES_UNAVAILABLE,
        /** Hidden, but not for any reason checked here */
        UNEXPLAINED
    }

    /**
     * Hidden triples are grouped by this, as they usually share a few distinct labels
     */
    private record Denial(Set<Reason> reasons, String label, boolean defaultLabel, String distribution) {
    }

    private record LabelResult(Reason reason, List<Unmet> unmet) {
    }

    private final DatasetGraphABAC dataset;
    private final Node labelsGraph;
    private final UserLookup userLookup;
    private final int maxTriples;
    private final Clock clock;

    /**
     * Creates a new service
     *
     * @param dataset     Dataset
     * @param labelsGraph Graph holding label metadata, which is never data, {@code null} if there is none
     * @param userLookup  Looks up users in the Auth Server, {@code null} if not configured, in which case users of a
     *                    dataset that takes attributes from the Auth Server can only be explained with supplied
     *                    attributes
     */
    public ExplainService(DatasetGraphABAC dataset, Node labelsGraph, UserLookup userLookup) {
        this(dataset, labelsGraph, userLookup, MAX_TRIPLES, Clock.systemUTC());
    }

    ExplainService(DatasetGraphABAC dataset, Node labelsGraph, UserLookup userLookup, int maxTriples, Clock clock) {
        this.dataset = dataset;
        this.labelsGraph = labelsGraph;
        this.userLookup = userLookup;
        this.maxTriples = maxTriples;
        this.clock = clock;
    }

    /**
     * Explains what a user can see
     * <p>
     * Whether the user can query the dataset at all (their account, their roles and permissions, and the attributes the
     * dataset requires) is reported in {@code checks}, separately from how much of each item is visible to them. Each
     * item's {@code access} combines the two.
     * </p>
     *
     * @param request     Request
     * @param callerToken Token of the administrator asking, which users are looked up with
     * @param authorizer  Decides whether the user may query the dataset, from their roles and permissions
     * @return Response body
     */
    public ObjectNode explain(ExplainRequest request, String callerToken, DatasetAuthorizer authorizer) {
        final ObjectNode response = OBJECT_MAPPER.createObjectNode();
        response.put("evaluatedAt", this.clock.instant().toString());
        response.put("hypothetical", request.attributes() != null);
        final ObjectNode user = response.putObject("user");
        user.put("username", request.username());
        final ObjectNode checks = OBJECT_MAPPER.createObjectNode();

        // Account, roles and permissions always come from the Auth Server, if users are looked up. Attributes come from
        // wherever this dataset's own queries get them: the request, if its store says so (the Auth Server's does, with
        // or without a cache around it), otherwise the store itself, by username.
        final boolean authServerAttributes =
                this.dataset.attributesStore() != null && this.dataset.attributesStore().attributesFromRequest();
        final AttributeValueSet attributes;
        final String source;
        final Basis basis;
        final String unavailable;
        if (request.attributes() != null) {
            attributes = request.attributes();
            source = "request";
            basis = Basis.SUPPLIED;
            unavailable = null;
            final String notLookedUp = "Attributes were supplied, so the user wasn't looked up";
            check(checks, "account", Outcome.NOT_EVALUATED, notLookedUp);
            check(checks, "datasetAuthorisation", authorizer.decide(null, null), authorizer, notLookedUp);
        } else {
            UserLookup.User found = null;
            String lookupFailure = null;
            if (this.userLookup != null) {
                try {
                    found = this.userLookup.lookup(request.username(), callerToken);
                } catch (UserLookupException e) {
                    LOGGER.warn("Failed to look up user to explain access for: {}", e.getMessage());
                    lookupFailure = e.getMessage();
                }
            }
            if (found != null) {
                user.put("id", found.id());
                user.put("active", found.active());
                if (found.roles() != null) {
                    user.set("roles", OBJECT_MAPPER.valueToTree(found.roles()));
                }
                if (found.permissions() != null) {
                    user.set("permissions", OBJECT_MAPPER.valueToTree(found.permissions()));
                }
                if (found.active()) {
                    check(checks, "account", Outcome.ALLOWED, null);
                } else {
                    check(checks, "account", Outcome.DENIED, null).putArray("reasons")
                                                                  .add(Reason.USER_INACTIVE.name());
                }
                check(checks, "datasetAuthorisation", authorizer.decide(found.roles(), found.permissions()),
                      authorizer, "The Auth Server didn't say what the user's roles and permissions are");
            } else {
                final String why = lookupFailure != null ? lookupFailure :
                                   "Users are only looked up when " + FMod_Explain.EXPLAIN_USER_LOOKUP_URL + " is set";
                check(checks, "account", Outcome.NOT_EVALUATED, why);
                check(checks, "datasetAuthorisation", authorizer.decide(null, null), authorizer, why);
            }

            if (!authServerAttributes) {
                // Looked up by username, as the user's own queries are
                attributes = this.dataset.attributesForUser().apply(request.username());
                source = "dataset";
                basis = Basis.DATASET_STORE;
                unavailable = "The dataset's attribute store has no user with this username, so refuses their requests";
            } else if (found != null) {
                attributes = found.attributes();
                source = "auth-server";
                basis = Basis.CURRENT_ACCOUNT;
                unavailable = null;
            } else {
                // The user's queries get their attributes from their own token, so the only way to know them is to
                // look the user up. Never falls back to anything held by username, as usernames aren't unique (TC-872).
                return attributesUnavailable(response, user, checks, request, lookupFailure != null ? lookupFailure :
                        "This dataset takes users' attributes from the Auth Server, so they can only be explained when "
                        + FMod_Explain.EXPLAIN_USER_LOOKUP_URL + " is set, or by supplying them as 'attributes'");
            }
        }
        if (attributes == null) {
            if (basis == Basis.DATASET_STORE) {
                // This is certain: ABAC_Request refuses requests from users the dataset's store doesn't know
                user.put("attributesSource", source);
                response.put("attributesBasis", basis.name());
                check(checks, "datasetAttributes", Outcome.DENIED, unavailable).putArray("reasons")
                                                                              .add(Reason.USER_UNKNOWN_TO_DATASET.name());
                response.set("checks", checks);
                final Access gate = gate(checks);
                final ArrayNode items = response.putArray("items");
                request.uris().forEach(uri -> addItem(items, uri, Verdict.UNKNOWN, gate));
                return response;
            }
            return attributesUnavailable(response, user, checks, request, unavailable);
        }
        user.put("attributesSource", source);
        response.put("attributesBasis", basis.name());
        user.set("attributes", attributesJson(attributes));

        // The same context, and view of the dataset, that ABAC_Request.decideDataset() sets up for the user's queries
        final CxtABAC cxt =
                CxtABAC.context(attributes, a -> this.dataset.attributesStore().getHierarchy(a), this.dataset);

        final AttributeExpr datasetAccess = this.dataset.getAccessAttributes();
        final List<Unmet> datasetUnmet =
                datasetAccess != null ? LabelExplainer.explain(datasetAccess, cxt) : List.of();
        if (datasetUnmet.isEmpty()) {
            check(checks, "datasetAttributes", Outcome.ALLOWED, null);
        } else {
            final ObjectNode datasetAttributes = check(checks, "datasetAttributes", Outcome.DENIED, null);
            datasetAttributes.putArray("reasons").add(Reason.DATASET_DENIED.name());
            datasetAttributes.set("unmet", unmetJson(datasetUnmet));
        }
        response.set("checks", checks);

        // Visibility is worked out even if a check failed, so that it is known what the user would see once it is fixed
        final Access gate = gate(checks);
        final DatasetGraph visible = ABAC.filterDataset(this.dataset, cxt);
        final DistributionLifecycleStateFile lifecycle = lifecycleState();
        // As CQRSQueryEngine decides, for each query
        final boolean routedToNamedGraphs =
                Configurator.get(FMod_DistributionLifecycle.ROUTE_TO_NAMED_GRAPHS, Boolean::parseBoolean, false);
        final Map<Label, LabelResult> labelResults = new HashMap<>();
        final ArrayNode items = response.putArray("items");
        Txn.executeRead(this.dataset, () -> request.uris()
                                                   .forEach(uri -> explainItem(items, uri, visible, lifecycle,
                                                                               routedToNamedGraphs, cxt, labelResults,
                                                                               gate)));
        return response;
    }

    /**
     * Decides whether a user may query the dataset, from their roles and permissions
     */
    public interface DatasetAuthorizer {
        /**
         * Decides
         *
         * @param roles       Roles, {@code null} if not known
         * @param permissions Permissions, {@code null} if not known
         * @return Decision
         */
        UserAuthorization.Decision decide(Collection<String> roles, Collection<String> permissions);

        /**
         * Gets the request path that decisions are for
         *
         * @return Path
         */
        String path();
    }

    private static ObjectNode check(ObjectNode checks, String name, Outcome outcome, String detail) {
        final ObjectNode check = checks.putObject(name);
        check.put("outcome", outcome.name());
        if (detail != null) {
            check.put("detail", detail);
        }
        return check;
    }

    private static void check(ObjectNode checks, String name, UserAuthorization.Decision decision,
                              DatasetAuthorizer authorizer, String detailIfNotEvaluated) {
        final boolean notEvaluated = decision.outcome() == UserAuthorization.Outcome.NOT_EVALUATED;
        final ObjectNode check = check(checks, name, Outcome.valueOf(decision.outcome().name()),
                                       notEvaluated && decision.reasons().isEmpty() ? detailIfNotEvaluated : null);
        check.put("path", authorizer.path());
        if (!decision.reasons().isEmpty()) {
            check.set("reasons", OBJECT_MAPPER.valueToTree(decision.reasons()));
        }
    }

    /**
     * Gets what the checks that apply to the whole dataset mean for each item, {@code null} if they don't stop the user
     * getting what is visible to them
     */
    private static Access gate(ObjectNode checks) {
        boolean undetermined = false;
        for (JsonNode check : checks) {
            final Outcome outcome = Outcome.valueOf(check.path("outcome").asText());
            if (outcome == Outcome.DENIED) {
                return Access.DENIED;
            }
            undetermined |= outcome == Outcome.NOT_EVALUATED;
        }
        return undetermined ? Access.NOT_DETERMINED : null;
    }

    private static ObjectNode attributesUnavailable(ObjectNode response, ObjectNode user, ObjectNode checks,
                                                    ExplainRequest request, String detail) {
        user.put("attributesSource", "none");
        response.put("attributesBasis", Basis.NONE.name());
        check(checks, "datasetAttributes", Outcome.NOT_EVALUATED, detail);
        response.set("checks", checks);
        response.put("reason", Reason.USER_ATTRIBUTES_UNAVAILABLE.name());
        response.put("detail", detail);
        final Access gate = gate(checks);
        final ArrayNode items = response.putArray("items");
        request.uris().forEach(uri -> addItem(items, uri, Verdict.UNKNOWN, gate));
        return response;
    }

    private void explainItem(ArrayNode items, String uri, DatasetGraph visibleView,
                             DistributionLifecycleStateFile lifecycle, boolean routedToNamedGraphs, CxtABAC cxt,
                             Map<Label, LabelResult> labelResults, Access gate) {
        final Map<Denial, Integer> denials = new LinkedHashMap<>();
        final Map<String, List<Unmet>> unmetByLabel = new HashMap<>();
        final Set<Node> activeGraphs = lifecycle != null ? lifecycle.activeGraphNodes() : Set.of();
        int total = 0;
        int visible = 0;
        int unevaluable = 0;
        boolean truncated = false;

        final Iterator<Quad> quads =
                this.dataset.getData().find(Node.ANY, NodeFactory.createURI(uri), Node.ANY, Node.ANY);
        try {
            while (quads.hasNext()) {
                final Quad quad = quads.next();
                if (this.labelsGraph != null && this.labelsGraph.equals(quad.getGraph())) {
                    continue;
                }
                if (total == this.maxTriples) {
                    truncated = true;
                    break;
                }
                total++;
                final boolean unqueried = routedToNamedGraphs && quad.isDefaultGraph();
                final Boolean isVisible = unqueried ? Boolean.FALSE : isVisible(visibleView, quad);
                if (isVisible == null) {
                    unevaluable++;
                }
                if (Boolean.TRUE.equals(isVisible)) {
                    visible++;
                } else {
                    final Denial denial = explainDenial(quad, lifecycle, unqueried, activeGraphs, cxt, labelResults,
                                                        unmetByLabel);
                    denials.merge(denial, 1, Integer::sum);
                }
            }
        } finally {
            Iter.close(quads);
        }

        // Only reached if the user gets past the dataset's checks, which come first
        final ObjectNode item = addItem(items, uri, verdict(total, visible, truncated),
                                        gate == null && unevaluable > 0 ? Access.FAILED : gate);
        final ObjectNode triples = item.putObject("triples");
        triples.put("total", total);
        triples.put("visible", visible);
        if (unevaluable > 0) {
            triples.put("unevaluable", unevaluable);
        }
        if (truncated) {
            triples.put("truncated", true);
        }
        final ArrayNode denialsJson = item.putArray("denials");
        denials.forEach((denial, count) -> denialsJson.add(
                denialJson(denial, count, lifecycle, unmetByLabel.get(denial.label()))));
    }

    private static Verdict verdict(int total, int visible, boolean truncated) {
        if (total == 0) {
            return Verdict.NOT_FOUND;
        } else if (visible > 0 && visible < total) {
            return Verdict.PARTIAL;
        } else if (truncated) {
            // All those examined agree, but the rest may not
            return Verdict.UNKNOWN;
        }
        return visible == total ? Verdict.VISIBLE : Verdict.HIDDEN;
    }

    /**
     * Gets whether the user's view has the quad, {@code null} if it can't be worked out because filtering fails, as it
     * then also fails for the user's queries
     */
    private static Boolean isVisible(DatasetGraph visibleView, Quad quad) {
        try {
            return visibleView.contains(quad);
        } catch (RuntimeException e) {
            LOGGER.debug("Filtering failed while explaining access", e);
            return null;
        }
    }

    /**
     * Checks everything that could hide a triple, rather than stopping at the first, so that fixing one problem isn't
     * followed by the discovery of another
     */
    private Denial explainDenial(Quad quad, DistributionLifecycleStateFile lifecycle, boolean unqueried,
                                 Set<Node> activeGraphs, CxtABAC cxt, Map<Label, LabelResult> labelResults,
                                 Map<String, List<Unmet>> unmetByLabel) {
        final Set<Reason> reasons = EnumSet.noneOf(Reason.class);
        if (unqueried) {
            reasons.add(Reason.DEFAULT_GRAPH_NOT_QUERIED);
        }
        final String distribution = quad.isDefaultGraph() ? null :
                quad.getGraph().isURI() ? quad.getGraph().getURI() : quad.getGraph().toString();
        if (lifecycle != null && distribution != null && !activeGraphs.contains(quad.getGraph())) {
            reasons.add(Reason.DISTRIBUTION_NOT_ACTIVE);
        }

        Label label = this.dataset.labelsStore() != null ? this.dataset.labelsStore().labelForQuad(quad) : null;
        final boolean defaulted = label == null;
        if (defaulted) {
            label = this.dataset.getDefaultLabel() != null ? this.dataset.getDefaultLabel() :
                    SysABAC.systemDefaultTripleAttributes;
        }
        final LabelResult result = labelResults.computeIfAbsent(label, l -> explainLabel(l, cxt));
        if (result.reason() != null) {
            reasons.add(result.reason());
            unmetByLabel.put(label.getText(), result.unmet());
        }
        if (reasons.isEmpty()) {
            reasons.add(Reason.UNEXPLAINED);
        }
        return new Denial(reasons, label.getText(), defaulted, distribution);
    }

    private static LabelResult explainLabel(Label label, CxtABAC cxt) {
        try {
            final List<Unmet> unmet = LabelExplainer.explain(AE.parseExpr(label.getText()), cxt);
            return new LabelResult(unmet.isEmpty() ? null : Reason.LABEL_DENIED, unmet);
        } catch (RuntimeException e) {
            LOGGER.debug("Label could not be evaluated while explaining access", e);
            return new LabelResult(Reason.LABEL_INVALID, List.of());
        }
    }

    /**
     * Gets the distribution states the dataset is filtered with
     *
     * @return Distribution states, or {@code null} if this dataset isn't filtered by distribution
     */
    private DistributionLifecycleStateFile lifecycleState() {
        if (this.dataset.getFilterProvider() instanceof DistributionLifecycleDatasetFilterProvider) {
            return new DistributionLifecycleStateFile(Path.of(FMod_DistributionLifecycle.stateFilePath()),
                                                      Configurator.get(
                                                              FMod_DistributionLifecycle.DISTRIBUTION_LIFECYCLE_APP_ID));
        }
        return null;
    }

    private static ObjectNode addItem(ArrayNode items, String uri, Verdict visibility, Access gate) {
        final ObjectNode item = items.addObject();
        item.put("uri", uri);
        item.put("visibility", visibility.name());
        // Where nothing stops the user querying the dataset, their queries get what is visible to them
        item.put("access", gate != null ? gate.name() : visibility.name());
        return item;
    }

    private static ObjectNode denialJson(Denial denial, int count, DistributionLifecycleStateFile lifecycle,
                                         List<Unmet> unmet) {
        final ObjectNode node = OBJECT_MAPPER.createObjectNode();
        node.put("triples", count);
        final ArrayNode reasons = node.putArray("reasons");
        denial.reasons().forEach(r -> reasons.add(r.name()));
        if (denial.distribution() != null) {
            final ObjectNode distribution = node.putObject("distribution");
            distribution.put("id", denial.distribution());
            if (lifecycle != null) {
                final String state = lifecycle.distributionState(denial.distribution());
                distribution.put("state", state != null ? state : "Unregistered");
            }
        }
        node.put("label", denial.label());
        if (denial.defaultLabel()) {
            node.put("defaultLabel", true);
        }
        if (unmet != null && !unmet.isEmpty()) {
            node.set("unmet", unmetJson(unmet));
        }
        return node;
    }

    private static ArrayNode unmetJson(Collection<Unmet> unmet) {
        final ArrayNode array = OBJECT_MAPPER.createArrayNode();
        unmet.forEach(u -> array.add(u.toJson()));
        return array;
    }

    static ObjectNode attributesJson(AttributeValueSet attributes) {
        final Map<String, Set<String>> sorted = new TreeMap<>();
        attributes.attributeValues(av -> sorted.computeIfAbsent(av.attribute().name(), k -> new TreeSet<>())
                                               .add(plainValue(av.value())));
        return OBJECT_MAPPER.valueToTree(sorted);
    }

    /**
     * Gets a value as the Auth Server has it, without the quotes it would need in a label
     */
    private static String plainValue(ValueTerm value) {
        return value.isString() ? value.getString() : value.asString();
    }
}
