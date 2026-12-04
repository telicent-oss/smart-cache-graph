/*
 *  Copyright (c) Telicent Ltd.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.telicent.core;

import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.payloads.RdfPayload;
import io.telicent.smart.cache.security.data.labels.DatasetGraphLabelled;
import io.telicent.smart.cache.security.data.labels.SecurityLabels;
import io.telicent.smart.cache.sources.Event;
import io.telicent.smart.cache.sources.TelicentHeaders;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.fuseki.FusekiConfigException;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.kafka.common.FusekiSink;
import org.apache.jena.sparql.core.Quad;
import org.apache.kafka.common.utils.Bytes;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * An event sink that handles incoming events from Fuseki Kafka connector applying them, and their security labels, to a
 * {@link DatasetGraphLabelled} instance
 * <p>
 * Each event's security label is read from one header, {@value TelicentHeaders#SECURITY_LABEL} unless configured
 * otherwise via {@value #SECURITY_LABEL_HEADER}, see {@link #configuredSecurityLabelHeader()}.
 * </p>
 */
@SuppressWarnings("java:S3776")
public class SmartCacheGraphSink extends FusekiSink<DatasetGraphLabelled> {

    /**
     * Configuration variable naming the event header from which each event's security label is read.  Either
     * {@value TelicentHeaders#SECURITY_LABEL} (the default, carrying RDF-ABAC labels) or
     * {@value TelicentHeaders#POLICY_INFORMATION_HEADER} (carrying EDH/IDH JSON labels), whichever the installed data
     * security plugin understands.
     */
    public static final String SECURITY_LABEL_HEADER = "SECURITY_LABEL_HEADER";

    private final boolean routeToNamedGraphs;
    private final String securityLabelHeader;

    /**
     * Creates a sink that reads each event's security label from the {@value TelicentHeaders#SECURITY_LABEL} header
     *
     * @param dataset            Labelled dataset to apply events to
     * @param routeToNamedGraphs Whether to route each event into the named graph given by its distribution ID
     */
    public SmartCacheGraphSink(DatasetGraphLabelled dataset, boolean routeToNamedGraphs) {
        this(dataset, routeToNamedGraphs, TelicentHeaders.SECURITY_LABEL);
    }

    /**
     * Creates a sink that reads each event's security label from the given header
     *
     * @param dataset             Labelled dataset to apply events to
     * @param routeToNamedGraphs  Whether to route each event into the named graph given by its distribution ID
     * @param securityLabelHeader Event header from which each event's security label is read
     */
    public SmartCacheGraphSink(DatasetGraphLabelled dataset, boolean routeToNamedGraphs, String securityLabelHeader) {
        super(dataset);
        this.routeToNamedGraphs = routeToNamedGraphs;
        this.securityLabelHeader = Objects.requireNonNull(securityLabelHeader, "Security label header cannot be null");
    }

    /**
     * Gets the event header from which security labels should be read, as configured via
     * {@value #SECURITY_LABEL_HEADER}
     * <p>
     * When not configured, or blank, this is {@value TelicentHeaders#SECURITY_LABEL}.  Header names are matched
     * ignoring case and returned in their canonical form.  Any other value is refused, since reading labels from the
     * wrong header would leave every event without its intended label.
     * </p>
     *
     * @return Event header name
     * @throws FusekiConfigException Thrown if the configured value is not a supported security label header
     */
    public static String configuredSecurityLabelHeader() {
        final String configured = Configurator.get(SECURITY_LABEL_HEADER);
        if (StringUtils.isBlank(configured)) {
            return TelicentHeaders.SECURITY_LABEL;
        }
        for (String supported : List.of(TelicentHeaders.SECURITY_LABEL, TelicentHeaders.POLICY_INFORMATION_HEADER)) {
            if (supported.equalsIgnoreCase(configured.strip())) {
                return supported;
            }
        }
        throw new FusekiConfigException(
                SECURITY_LABEL_HEADER + " must be " + TelicentHeaders.SECURITY_LABEL + " or "
                + TelicentHeaders.POLICY_INFORMATION_HEADER + " but was " + configured.strip());
    }

    /**
     * Gets the event header from which this sink reads each event's security label
     *
     * @return Event header name
     */
    public String getSecurityLabelHeader() {
        return this.securityLabelHeader;
    }

    @Override
    protected void applyRdfPatchEvent(Event<Bytes, RdfPayload> event) {
        // NB - A RDF Patch might have transaction boundaries in it, so we use our derived applicator class as
        //      that handles those sensibly.  Transaction boundaries can still lead to failures if the
        //      transaction boundaries in the patch are not valid.
        //      The implementation used here also ensures that labels are applied to the labels store as appropriate
        final String distributionId = getDistributionId(event);
        final var apply = new RDFChangesApplyWithLabels(this.dataset, getEventSecurityLabel(event), distributionId);
        event.value().getPatch().apply(apply);
        apply.applyPendingSecurityLabels();
    }

    @Override
    @SuppressWarnings("resources")
    protected void applyDatasetEvent(Event<Bytes, RdfPayload> event) {
        final String distributionId = getDistributionId(event);
        // Find the Security-Label for this event, if any
        final SecurityLabels<?> eventSecurityLabel = getEventSecurityLabel(event);
        final Node targetGraph = this.routeToNamedGraphs ? NodeFactory.createURI(distributionId) : null;
        final Set<Quad> pendingSecurityLabels = new LinkedHashSet<>();

        // Copy across quads, updating the labels store as needed
        event.value().getDataset().stream().forEach(q -> {
            if (q.getGraph().equals(this.dataset.labelsGraphName())) {
                // Ignore, labels graph is only metadata and not written to target dataset
                return;
            }
            if (routeToNamedGraphs) {
                final var rerouted = Quad.create(targetGraph, q.getSubject(), q.getPredicate(), q.getObject());
                this.dataset.add(rerouted);
                if (eventSecurityLabel != null) {
                    pendingSecurityLabels.add(rerouted);
                }
            }
            else {
                this.dataset.add(q);
                if (eventSecurityLabel != null) {
                    // Specific label for this event
                    pendingSecurityLabels.add(q);
                }
            }
            // NB - If no specific label for this event, dataset default will apply at read time, no need to set
            //      anything in the labels store
        });

        if (eventSecurityLabel != null && !pendingSecurityLabels.isEmpty()) {
            this.dataset.addLabels(pendingSecurityLabels, eventSecurityLabel);
        }

        // Apply fine-grained labels graph (if any) to the labels store
        final Graph labelsGraph = event.value().getDataset().getGraph(this.dataset.labelsGraphName());
        if (labelsGraph != null && !labelsGraph.isEmpty()) {
            this.dataset.addLabelsGraph(labelsGraph);
        }
    }

    private SecurityLabels<?> getEventSecurityLabel(Event<Bytes, RdfPayload> event) {
        final String rawLabel = event.lastHeader(this.securityLabelHeader);
        // NB - A malformed label is rejected here, before anything is written
        return StringUtils.isNotBlank(rawLabel) ?
               this.dataset.labelsParser().parseSecurityLabels(rawLabel.getBytes(StandardCharsets.UTF_8)) : null;
    }

    private String getDistributionId(Event<Bytes, RdfPayload> event) {
        if (!this.routeToNamedGraphs) {
            return null;
        }
        String distributionId = event.lastHeader(TelicentHeaders.DISTRIBUTION_ID);
        if (StringUtils.isBlank(distributionId)) {
            throw new IllegalArgumentException("No distribution id specified when in routing mode");
        }
        return distributionId;
    }

    @Override
    public String toString() {
        return "SmartCacheGraphSink()";
    }

}
