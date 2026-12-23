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

import io.telicent.access.FMod_AccessQuery;
import io.telicent.backup.FMod_BackupData;
import io.telicent.core.auth.FMod_JwtServletAuth;
import io.telicent.graphql.FMod_TelicentGraphQL;
import io.telicent.jena.fuseki.config.yaml.ConfigStruct;
import io.telicent.jena.fuseki.config.yaml.RDFConfigGenerator;
import io.telicent.jena.fuseki.config.yaml.YAMLConfigParser;
import io.telicent.explain.FMod_Explain;
import io.telicent.labels.FMod_LabelsQuery;
import io.telicent.otel.FMod_OpenTelemetry;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import org.apache.commons.lang3.Strings;
import org.apache.jena.atlas.lib.Version;
import org.apache.jena.fuseki.main.FusekiMain;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.sys.FusekiModule;
import org.apache.jena.fuseki.main.sys.FusekiModules;
import org.apache.jena.rdf.model.Model;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


public class SmartCacheGraph {

    private SmartCacheGraph() {
        // Static utility class, not intended to be instantiated.
    }
    /**
     * Software version taken from the jar file.
     */
    public static final String VERSION = version();

    public static final Logger log = LoggerFactory.getLogger(SmartCacheGraph.class);

    private static String version() {
        return Version.versionForClass(SmartCacheGraph.class).orElse("<development>");
    }

    /**
     * FusekiServer.Builder for a Fuseki server configured for SmartCacheGraph
     */
    public static FusekiServer.Builder smartCacheGraphBuilder() {
        return FusekiServer.create().fusekiModules(modules());
    }

    /**
     * Builder for a Fuseki server configured for SmartCacheGraph
     */
    public static FusekiServer construct(String... args) {
        convertYamlConfigToRDF(args);
        return FusekiMain
                .builder(modules(), args)
                .enablePing(true)
                .build();
    }

    /**
     * Set up a builder for a Fuseki/SmartCacheGraph (used when embedding and testing SmartCacheGraph)
     */
    public static FusekiServer.Builder serverBuilder() {
        FusekiModules fmods = modules();
        return FusekiServer.create().fusekiModules(fmods).enablePing(true);
    }

    /**
     * The fixed set of Fuseki Modules that are explicitly configured for the FusekiServer instance built for SCG
     * <p>
     * Only modules in this list are loaded. Use of {@link java.util.ServiceLoader} and
     * {@link org.apache.jena.fuseki.main.sys.FusekiAutoModule} for loading additional modules is not supported.
     * </p>
     *
     * @return FusekiModules
     */
    public static FusekiModules modules() {
        List<FusekiModule> mods = new ArrayList<>();
        DataSecurityPlugin dataSecurityPlugin = DataSecurityPluginLoader.load();
        mods.add(new FMod_CQRS());
        // Only add the ABAC mode when authentication is enabled
        if (isAuthEnabled()) {
            final Optional<FusekiModule> labelsModule = dataSecurityPlugin.prepareLabelsModule();
            if(labelsModule.isPresent()){
                mods.add(labelsModule.get());
            } else {
                log.warn("Authentication is enabled but no security labels module found.");
            }
        }

        // Initial compaction gets applied twice, once before Kafka module and once after, this is because we want to
        // clean up any bloat from previous instances of the service before we read new data from Kafka.  Then we want
        // to clean up any further bloat created by catching up with Kafka.
        // The same instance of the module is used in both places so it can use an instance variable to track the
        // database sizes and see if further compactions are needed
        FMod_InitialCompaction compaction = new FMod_InitialCompaction();
        if (isInitialCompactionEnabled()) {
            mods.add(compaction);
        }

        FMod_DistributionLifecycle distributionLifecycle = new FMod_DistributionLifecycle();
        if (isKafkaEnabled()) {
            mods.add(new FMod_FusekiKafkaSCG(distributionLifecycle));
        }
        mods.addAll(List.of(
                new FMod_JwtServletAuth()
                , new FMod_OpenTelemetry()
                , new FMod_MemoryInfo()
                , new FMod_VersionInfo()
                , new FMod_TelicentGraphQL()
                , new FMod_RequestIDFilter()
                , new FMod_JettyOutputBuffer()
                , new FMod_DatasetAvailabilityFilter()
                , new FMod_Readiness()
                , distributionLifecycle
                , new FMod_BackupData()
                , new FMod_LabelsQuery()
                , new FMod_AccessQuery()
                , new FMod_Explain()
        ));

        // Initial compaction gets added again per the earlier comments
        if (isInitialCompactionEnabled()) {
            mods.add(compaction);
        }
        return FusekiModules.create(mods);
    }

    private static boolean isAuthEnabled() {
        String jwksUrl = Configurator.get(AuthConstants.ENV_JWKS_URL);
        return !Objects.equals(jwksUrl, AuthConstants.AUTH_DISABLED);
    }

    private static boolean isInitialCompactionEnabled() {
        return !Configurator.get(FMod_InitialCompaction.DISABLE_INITIAL_COMPACTION, Boolean::parseBoolean, false);
    }

    private static boolean isKafkaEnabled() {
        String disableKafka = Configurator.get("scg.disable.kafka");
        if (disableKafka == null) {
            disableKafka = System.getProperty("scg.disable.kafka");
        }
        return !Boolean.parseBoolean(disableKafka);
    }

    // S5443: The generated config is an internal temporary file in the single-process Graph container.
    // S3776: Keep config argument detection, YAML conversion and replacement-path handling together.
    @SuppressWarnings({"java:S3776", "java:S5443"})
    private static void convertYamlConfigToRDF(String... args) {
        YAMLConfigParser ycp = new YAMLConfigParser();
        RDFConfigGenerator rcg = new RDFConfigGenerator();
        String configPath;
        String pattern = ".*\\.(yaml|yml)$";
        Pattern regex = Pattern.compile(pattern);
        for (int i = 0; i < args.length; i++) {
            if (Strings.CI.equalsAny(args[i], "--config", "--conf") && i + 1 < args.length ) {
                configPath = args[i + 1];
                Matcher matcher = regex.matcher(configPath);
                if (matcher.matches()) {
                    try {
                        ConfigStruct configStruct = ycp.runYAMLParser(configPath);
                        Model configModel = rcg.createRDFModel(configStruct);

                        File rdfConfigPath = File.createTempFile("generated-config-", ".ttl");
                        rdfConfigPath.deleteOnExit();

                        try (FileOutputStream out = new FileOutputStream(rdfConfigPath)) {
                            configModel.write(out, "TTL", new File(configPath).getAbsoluteFile().getParentFile().toURI().toString());
                            args[i + 1] = rdfConfigPath.getPath();
                        } catch (IOException e) {
                            log.error("Failed to write generated RDF config", e);
                            throw new RuntimeException("Failed to write generated RDF config", e);
                        }
                    } catch (RuntimeException ex) {
                        throw new RuntimeException("Failure parsing the YAML config file: " + ex.getMessage(), ex);
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to parse the YAML config file", e);
                    }
                }
            }
        }
    }
}
