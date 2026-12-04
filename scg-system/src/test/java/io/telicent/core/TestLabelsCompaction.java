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

import io.telicent.smart.cache.security.data.DataSecurityException;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.smart.cache.storage.CompactException;
import io.telicent.smart.cache.storage.CompactStatus;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class TestLabelsCompaction {

    @Test
    void genericCompactionUsesStatusAndPropagatesFailure() throws Exception {
        final DatasetGraph dataset = DatasetGraphFactory.createTxnMem();
        final var plugin = mock(DataSecurityPlugin.class);
        final var capability = mock(LabelsMaintenanceTestSupport.MaintainableLabelsStore.class);
        LabelsMaintenanceTestSupport.withLabelsStore(plugin, dataset, capability);
        try (var loader = mockStatic(DataSecurityPluginLoader.class)) {
            loader.when(DataSecurityPluginLoader::load).thenReturn(plugin);
            when(capability.compact()).thenReturn(new CompactStatus(10, 5, java.time.Instant.now(), java.time.Instant.now()));
            CompactionService.compactLabels(dataset);
            verify(capability).compact();
            when(capability.compact()).thenThrow(new CompactException("compaction failed"));
            final DataSecurityException error = assertThrows(DataSecurityException.class,
                    () -> CompactionService.compactLabels(dataset));
            assertEquals("compaction failed", error.getMessage());
        }
    }

}
