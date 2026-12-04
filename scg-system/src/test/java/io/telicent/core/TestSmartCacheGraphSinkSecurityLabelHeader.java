package io.telicent.core;

import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.SysABAC;
import io.telicent.jena.abac.attributes.syntax.AEX;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.jena.abac.labels.LabelsStore;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.cache.payloads.RdfPayload;
import io.telicent.smart.cache.projectors.Sink;
import io.telicent.smart.cache.security.data.labels.DatasetGraphLabelled;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.smart.cache.sources.Event;
import io.telicent.smart.cache.sources.EventHeader;
import io.telicent.smart.cache.sources.Header;
import io.telicent.smart.cache.sources.TelicentHeaders;
import io.telicent.smart.cache.sources.memory.SimpleEvent;
import org.apache.jena.fuseki.FusekiConfigException;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdfpatch.changes.RDFChangesCollector;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.system.Txn;
import org.apache.kafka.common.utils.Bytes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * Tests which event header a {@link SmartCacheGraphSink} reads security labels from, and how that header is configured
 * via {@value SmartCacheGraphSink#SECURITY_LABEL_HEADER}.
 * <p>
 * Labels in these tests are RDF-ABAC labels, since that is the data security plugin available to these tests, however
 * the sink passes the raw header value to whichever plugin is installed so the label format does not matter here.
 * </p>
 */
public class TestSmartCacheGraphSinkSecurityLabelHeader {

    private static final Node SUBJECT = NodeFactory.createURI("http://example/s");
    private static final Node PREDICATE = NodeFactory.createURI("http://example/p");
    private static final Node OBJECT = NodeFactory.createURI("http://example/o");
    private static final Quad QUAD = Quad.create(Quad.defaultGraphIRI, SUBJECT, PREDICATE, OBJECT);

    private static final String SECURITY_LABEL_VALUE = "clearance=O";
    private static final String POLICY_INFORMATION_VALUE = "clearance=S";

    /**
     * The two payload shapes a {@link SmartCacheGraphSink} can receive, which flow through different code paths
     * ({@code applyDatasetEvent} vs {@code applyRdfPatchEvent}), so header selection is tested against both.
     */
    private enum PayloadType {
        DATASET {
            @Override
            RdfPayload payload() {
                final DatasetGraph dsg = DatasetGraphFactory.create();
                dsg.add(QUAD);
                return RdfPayload.of(dsg);
            }
        },
        PATCH {
            @Override
            RdfPayload payload() {
                final var collector = new RDFChangesCollector();
                collector.start();
                collector.add(QUAD.getGraph(), QUAD.getSubject(), QUAD.getPredicate(), QUAD.getObject());
                collector.finish();
                return RdfPayload.of(collector.getRDFPatch());
            }
        };

        abstract RdfPayload payload();
    }

    private DatasetGraphABAC dataset;
    private DatasetGraphLabelled labelled;
    private LabelsStore labelsStore;

    @BeforeEach
    public void setUp() {
        Configurator.setSingleSource(new PropertiesSource(new Properties()));
        this.labelsStore = spy(Labels.createLabelsStoreMem());
        this.dataset = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                                         AEX.strALLOW,
                                         this.labelsStore,
                                         SysABAC.denyLabel,
                                         new AttributesStoreLocal());
        this.labelled = DataSecurityPluginLoader.load().prepareLabelledDataset(this.dataset).orElseThrow();
    }

    @AfterEach
    public void tearDown() {
        Configurator.reset();
    }

    // --- Which header the sink reads --------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(PayloadType.class)
    public void givenDefaultSink_whenEventHasBothHeaders_thenSecurityLabelIsApplied(PayloadType payloadType) {
        // Given
        final var sink = new SmartCacheGraphSink(this.labelled, false);

        // When
        sendInWriteTxn(sink, event(payloadType, SECURITY_LABEL_VALUE, POLICY_INFORMATION_VALUE));

        // Then
        Assertions.assertEquals(TelicentHeaders.SECURITY_LABEL, sink.getSecurityLabelHeader());
        Assertions.assertEquals(Label.fromText(SECURITY_LABEL_VALUE), labelForQuad());
    }

    @ParameterizedTest
    @EnumSource(PayloadType.class)
    public void givenDefaultSink_whenEventHasOnlyPolicyInformation_thenNoLabelIsApplied(PayloadType payloadType) {
        // Given
        final var sink = new SmartCacheGraphSink(this.labelled, false);

        // When
        sendInWriteTxn(sink, event(payloadType, null, POLICY_INFORMATION_VALUE));

        // Then
        Assertions.assertFalse(datasetIsEmpty());
        verify(this.labelsStore, never()).addAll(any(), any());
    }

    @ParameterizedTest
    @EnumSource(PayloadType.class)
    public void givenPolicyInformationSink_whenEventHasBothHeaders_thenPolicyInformationIsApplied(
            PayloadType payloadType) {
        // Given
        final var sink =
                new SmartCacheGraphSink(this.labelled, false, TelicentHeaders.POLICY_INFORMATION_HEADER);

        // When
        sendInWriteTxn(sink, event(payloadType, SECURITY_LABEL_VALUE, POLICY_INFORMATION_VALUE));

        // Then
        Assertions.assertEquals(TelicentHeaders.POLICY_INFORMATION_HEADER, sink.getSecurityLabelHeader());
        Assertions.assertEquals(Label.fromText(POLICY_INFORMATION_VALUE), labelForQuad());
    }

    @ParameterizedTest
    @EnumSource(PayloadType.class)
    public void givenPolicyInformationSink_whenEventHasOnlySecurityLabel_thenNoLabelIsApplied(
            PayloadType payloadType) {
        // Given
        final var sink =
                new SmartCacheGraphSink(this.labelled, false, TelicentHeaders.POLICY_INFORMATION_HEADER);

        // When
        sendInWriteTxn(sink, event(payloadType, SECURITY_LABEL_VALUE, null));

        // Then
        Assertions.assertFalse(datasetIsEmpty());
        verify(this.labelsStore, never()).addAll(any(), any());
    }

    @Test
    public void givenNullHeader_whenCreatingSink_thenFails() {
        // Given, When and Then
        Assertions.assertThrows(NullPointerException.class,
                                () -> new SmartCacheGraphSink(this.labelled, false, null));
    }

    // --- How the header is configured -------------------------------------------------------------------------------

    @Test
    public void givenNoConfiguration_whenGettingConfiguredHeader_thenSecurityLabel() {
        // Given, When and Then
        Assertions.assertEquals(TelicentHeaders.SECURITY_LABEL, SmartCacheGraphSink.configuredSecurityLabelHeader());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "  " })
    public void givenBlankConfiguration_whenGettingConfiguredHeader_thenSecurityLabel(String value) {
        // Given
        configure(value);

        // When and Then
        Assertions.assertEquals(TelicentHeaders.SECURITY_LABEL, SmartCacheGraphSink.configuredSecurityLabelHeader());
    }

    @ParameterizedTest
    @ValueSource(strings = { "Policy-Information", "policy-information", "POLICY-INFORMATION", " Policy-Information " })
    public void givenPolicyInformationConfiguration_whenGettingConfiguredHeader_thenCanonicalPolicyInformation(
            String value) {
        // Given
        configure(value);

        // When and Then
        Assertions.assertEquals(TelicentHeaders.POLICY_INFORMATION_HEADER,
                                SmartCacheGraphSink.configuredSecurityLabelHeader());
    }

    @ParameterizedTest
    @ValueSource(strings = { "Security-Label", "security-label", " Security-Label " })
    public void givenSecurityLabelConfiguration_whenGettingConfiguredHeader_thenCanonicalSecurityLabel(String value) {
        // Given
        configure(value);

        // When and Then
        Assertions.assertEquals(TelicentHeaders.SECURITY_LABEL, SmartCacheGraphSink.configuredSecurityLabelHeader());
    }

    @ParameterizedTest
    @ValueSource(strings = { "X-Policy-Information", "Policy-Info", "Distribution-Id", "Security-Labels" })
    public void givenUnsupportedConfiguration_whenGettingConfiguredHeader_thenFails(String value) {
        // Given
        configure(value);

        // When
        FusekiConfigException e = Assertions.assertThrows(FusekiConfigException.class,
                                                          SmartCacheGraphSink::configuredSecurityLabelHeader);

        // Then
        Assertions.assertTrue(e.getMessage().contains(SmartCacheGraphSink.SECURITY_LABEL_HEADER));
    }

    // --- The Kafka module builds sinks with the configured header ---------------------------------------------------

    @Test
    public void givenPolicyInformationConfiguration_whenKafkaModuleBuildsSink_thenSinkReadsPolicyInformation()
            throws Exception {
        // Given
        configure(TelicentHeaders.POLICY_INFORMATION_HEADER);

        // When
        try (var sink = new FMod_FusekiKafkaSCG().getSinkBuilder().apply(this.dataset)) {
            sendInWriteTxn(sink, event(PayloadType.DATASET, SECURITY_LABEL_VALUE, POLICY_INFORMATION_VALUE));

            // Then
            Assertions.assertInstanceOf(SmartCacheGraphSink.class, sink);
            Assertions.assertEquals(TelicentHeaders.POLICY_INFORMATION_HEADER,
                                    ((SmartCacheGraphSink) sink).getSecurityLabelHeader());
            Assertions.assertEquals(Label.fromText(POLICY_INFORMATION_VALUE), labelForQuad());
        }
    }

    @Test
    public void givenNoConfiguration_whenKafkaModuleBuildsSink_thenSinkReadsSecurityLabel() throws Exception {
        // Given, When
        try (var sink = new FMod_FusekiKafkaSCG().getSinkBuilder().apply(this.dataset)) {

            // Then
            Assertions.assertInstanceOf(SmartCacheGraphSink.class, sink);
            Assertions.assertEquals(TelicentHeaders.SECURITY_LABEL,
                                    ((SmartCacheGraphSink) sink).getSecurityLabelHeader());
        }
    }

    @Test
    public void givenUnsupportedConfiguration_whenKafkaModuleBuildsSink_thenFails() {
        // Given
        configure("X-Policy-Information");
        final var kafka = new FMod_FusekiKafkaSCG();

        // When and Then
        Assertions.assertThrows(FusekiConfigException.class, kafka::getSinkBuilder);
    }

    // --- Helpers ----------------------------------------------------------------------------------------------------

    private static void configure(String securityLabelHeader) {
        final Properties properties = new Properties();
        properties.setProperty(SmartCacheGraphSink.SECURITY_LABEL_HEADER, securityLabelHeader);
        Configurator.setSingleSource(new PropertiesSource(properties));
    }

    private static Event<Bytes, RdfPayload> event(PayloadType payloadType, String securityLabel,
                                                  String policyInformation) {
        final List<EventHeader> headers = new ArrayList<>();
        if (securityLabel != null) {
            headers.add(new Header(TelicentHeaders.SECURITY_LABEL, securityLabel));
        }
        if (policyInformation != null) {
            headers.add(new Header(TelicentHeaders.POLICY_INFORMATION_HEADER, policyInformation));
        }
        return new SimpleEvent<>(headers, null, payloadType.payload());
    }

    private void sendInWriteTxn(Sink<Event<Bytes, RdfPayload>> sink, Event<Bytes, RdfPayload> event) {
        // The sink writes directly to the dataset, which is transactional, so drive it inside a write transaction.
        Txn.executeWrite(this.dataset, () -> sink.send(event));
    }

    private boolean datasetIsEmpty() {
        return Txn.calculateRead(this.dataset, () -> this.dataset.stream().findAny().isEmpty());
    }

    private Label labelForQuad() {
        return this.dataset.labelsStore().labelForQuad(QUAD);
    }
}
