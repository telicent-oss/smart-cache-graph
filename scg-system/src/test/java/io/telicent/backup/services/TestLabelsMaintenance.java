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

package io.telicent.backup.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.core.LabelsMaintenanceTestSupport;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.storage.*;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphService;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TestLabelsMaintenance {
    private final DatasetGraph dataset = DatasetGraphFactory.createTxnMem();
    private final GraphDatasetHandle dap = new GraphDatasetHandle("/test", GraphService.newBuilder().dataset(dataset).build());
    private final DataSecurityPlugin plugin = mock(DataSecurityPlugin.class);
    private final LabelsMaintenanceTestSupport.MaintainableLabelsStore capability =
            mock(LabelsMaintenanceTestSupport.MaintainableLabelsStore.class);
    private final DatasetBackupService service = new DatasetBackupService(null, plugin);
    private final ObjectNode result = new ObjectMapper().createObjectNode();

    @Test
    void genericBackupUsesDatasetCapabilityAndReportsStatus() {
        LabelsMaintenanceTestSupport.withLabelsStore(plugin, dataset, capability);
        when(capability.backup(any())).thenReturn(BackupStatus.builder().success(true).build());
        service.backupLabelStore(dap, "backup", result);
        assertTrue(result.path("success").asBoolean());
        verify(capability).backup(argThat(config -> config.getBackupLocation().equals("backup")));
    }

    @Test
    void backupStatusFailureIsReported() {
        LabelsMaintenanceTestSupport.withLabelsStore(plugin, dataset, capability);
        when(capability.backup(any())).thenReturn(BackupStatus.builder().success(false).errorMessage("disk full").build());
        service.backupLabelStore(dap, "backup", result);
        assertFalse(result.path("success").asBoolean());
        assertEquals("disk full", result.path("reason").asText());
    }

    @Test
    void genericRestoreReportsFailureAndException() {
        LabelsMaintenanceTestSupport.withLabelsStore(plugin, dataset, capability);
        when(capability.restore(any())).thenReturn(RestoreStatus.builder().success(false).errorMessage("bad backup").build());
        service.restoreLabelStore(dap, "backup", result);
        assertFalse(result.path("success").asBoolean());
        assertEquals("bad backup", result.path("reason").asText());
        verify(capability).restore(argThat(config -> config.getBackupLocation().equals("backup")));
        when(capability.restore(any())).thenThrow(new IllegalStateException("restore failed"));
        service.restoreLabelStore(dap, "backup", result);
        assertFalse(result.path("success").asBoolean());
        assertEquals("restore failed", result.path("reason").asText());
    }

    @Test
    void absentCapabilitiesAreReportedWithoutInvokingStorage() {
        service.backupLabelStore(dap, "backup", result);
        assertFalse(result.path("success").asBoolean());
        assertTrue(result.path("reason").asText().contains("backup"));
        service.restoreLabelStore(dap, "backup", result);
        assertFalse(result.path("success").asBoolean());
        assertTrue(result.path("reason").asText().contains("restore"));
        verifyNoInteractions(capability);
    }

}
