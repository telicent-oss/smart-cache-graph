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
package io.telicent.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.telicent.LibTestsSCG;
import io.telicent.backup.services.DatasetBackupService;
import io.telicent.backup.services.DatasetBackupService_Test;
import io.telicent.backup.utils.BackupUtils;
import io.telicent.core.SmartCacheGraph;
import io.telicent.jena.abac.core.Attributes;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import io.telicent.smart.caches.configuration.auth.policy.TelicentRoles;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.Strings;
import org.apache.jena.fuseki.main.FusekiMain;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.sys.FusekiModule;
import org.apache.jena.fuseki.main.sys.FusekiModules;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.fuseki.system.FusekiLogging;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.telicent.TestJwtServletAuth.*;
import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static org.apache.jena.graph.Graph.emptyGraph;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;

@SuppressWarnings("rawtypes")
public class TestBackupData {

    private static final String SUCCESS = "success";
    private static final String BACKUP_SUCCESS = "backup-success";
    private static final String ROLLBACK_POINT_BACKUP_ID = "rollback-point-backup-id";
    private static final String GOT = "Got: ";
    private static final String MEM = "--mem";
    private static final String HTTP_STATUS = "http-status";
    private static final String RESULT = "result";
    private static FusekiServer server;

    private FMod_BackupData testModule;

    private DatasetBackupService mockService;

    @TempDir
    Path backupDirectory;
    private String previousBackupDirectory;

    @BeforeEach
    public void createAndSetupServerDetails() throws Exception {
        previousBackupDirectory = BackupUtils.dirBackups;
        BackupUtils.dirBackups = backupDirectory.toString();
        DatasetBackupService_Test.clear();
        mockService = mock(DatasetBackupService.class);
        LibTestsSCG.setupAuthentication();
        LibTestsSCG.disableInitialCompaction();
        LibTestsSCG.enableBackups();
        FusekiLogging.setLogging();
        Attributes.buildStore(emptyGraph);
        testModule = new FMod_BackupData_Test();
    }

    @AfterEach
    void clearDown() throws Exception {
        try {
            if (server != null) {
                server.stop();
            }
        } finally {
            server = null;
            BackupUtils.dirBackups = previousBackupDirectory;
            DatasetBackupService_Test.clear();
            LibTestsSCG.teardownAuthentication();
            Configurator.reset();
            reset(mockService);
        }
    }

    private FusekiModules generateModulesAndReplaceWithTestModule() {
        List<FusekiModule> originalModules = SmartCacheGraph.modules().asList();
        List<FusekiModule> replacedModules = new ArrayList<>();
        for (FusekiModule module : originalModules) {
            if (module instanceof FMod_BackupData) {
                replacedModules.add(testModule);
            } else {
                replacedModules.add(module);
            }
        }
        return FusekiModules.create(replacedModules);
    }

    private FusekiServer buildServer(String... args) {
        return FusekiMain
                .builder(generateModulesAndReplaceWithTestModule(), args)
                .build().start();
    }

    private void verifyForbidden(String jwt, String path, String method, String expectedReason) throws IOException {
        // Given
        server = buildServer("--port=0", "--empty");

        // When
        HttpResponse<InputStream> createBackupResponse =
                makeAuthCallWithCustomToken(server, path, jwt, method);
        String body = IOUtils.toString(createBackupResponse.body(), StandardCharsets.UTF_8);

        // Then
        assertEquals(403, createBackupResponse.statusCode());
        assertTrue(Strings.CI.contains(body, expectedReason));
    }

    public static String tokenWithUserRoleOnly() {
        // A token which only has the USER role, not the ADMIN_SYSTEM role required to use the backup endpoints
        return LibTestsSCG.tokenBuilder("u1").claims(Map.of("roles", List.of(TelicentRoles.USER))).compact();
    }

    public static String tokenWithBackupReadPermission() {
        // A token which only has the backup.read permission which is insufficient to perform create/restore actions
        return LibTestsSCG.tokenBuilder("u1")
                          .claims(Map.of("roles", List.of(TelicentRoles.ADMIN_SYSTEM), "permissions",
                                         List.of(TelicentPermissions.Backup.READ)))
                          .compact();
    }

    @Test
    public void test_name() {
        // given
        testModule = new FMod_BackupData();
        // when
        // then
        assertFalse(testModule.name().isEmpty());
    }

    @Test
    public void test_unrecognised_path() {
        // given
        testModule = new FMod_BackupData();
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/does_not_work/", "test");
        // then
        assertEquals(404, createBackupResponse.statusCode());
    }

    @Test
    public void test_disabled() {
        // given
        LibTestsSCG.disableBackups();
        testModule = new FMod_BackupData();
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/create/", "test");
        // then
        assertEquals(404, createBackupResponse.statusCode());
    }


    @Test
    public void test_createBackup_emptyGraph() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/create", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
        Map responseMap = convertToMap(createBackupResponse);
        assertEquals("FULL", responseMap.get("backup-type"));
        assertEquals("test", responseMap.get("user"));
        // for debugging
        //debug(createBackupResponse);
    }

    @Test
    public void test_createBackup_emptyGraph_withSlash() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/create/", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
        Map responseMap = convertToMap(createBackupResponse);
        assertEquals("FULL", responseMap.get("backup-type"));
        assertEquals("test", responseMap.get("user"));
        // for debugging
        //debug(createBackupResponse);
    }


    @Test
    public void test_createBackup_withName_emptyGraph() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/create/new-backup", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
        Map responseMap = convertToMap(createBackupResponse);
        assertEquals("new-backup", responseMap.get("backup-type"));
        assertEquals("test", responseMap.get("user"));
        // for debugging
        //debug(createBackupResponse);
    }

    @Test
    public void test_createBackup_withName_emptyGraph_extraSlash() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/create/new-backup/", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
        Map responseMap = convertToMap(createBackupResponse);
        assertEquals("new-backup", responseMap.get("backup-type"));
        assertEquals("test", responseMap.get("user"));
        assertFalse(responseMap.containsKey("description"));
        // for debugging
//        debug(createBackupResponse);
    }


    @Test
    public void test_createBackup_withDescription_emptyGraph() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/create?description=abc", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
        Map responseMap = convertToMap(createBackupResponse);
        assertEquals("FULL", responseMap.get("backup-type"));
        assertEquals("test", responseMap.get("user"));
        assertEquals("abc", responseMap.get("description"));
        // for debugging
        //debug(createBackupResponse);
    }

    @Test
    public void test_createBackup_withNameAndDescription_emptyGraph() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/create?description=abc&backup-name=new-backup", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
        Map responseMap = convertToMap(createBackupResponse);
        assertEquals("FULL", responseMap.get("backup-type"));
        assertEquals("new-backup", responseMap.get("backup-name"));
        assertEquals("test", responseMap.get("user"));
        assertEquals("abc", responseMap.get("description"));
        // for debugging
        //debug(createBackupResponse);
    }

    @Test
    public void test_createBackup_withName_emptyGraph_provideDataset() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/create/ds?backup-name=new-backup", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
        Map responseMap = convertToMap(createBackupResponse);
        assertEquals("ds", responseMap.get("backup-type"));
        assertEquals("new-backup", responseMap.get("backup-name"));
        assertEquals("test", responseMap.get("user"));
        // for debugging
        //debug(createBackupResponse);
    }

    @Test
    public void givenUserWithWrongRoles_whenCreatingBackup_thenForbidden() throws IOException {
        verifyForbidden(tokenWithUserRoleOnly(),
                           "$/backups/create", "POST", "requires roles");
    }

    @Test
    public void givenUserWithInsufficientPermissions_whenCreatingBackup_thenForbidden() throws IOException {
        verifyForbidden(tokenWithBackupReadPermission(), "$/backups/create", "POST", "requires permissions");
    }

    @Test
    public void test_createBackup_async_emptyGraph() {
        server = buildServer("--port=0", "--empty");

        HttpResponse<InputStream> submitResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/create?async=true&description=abc&backup-name=new-backup",
                                         "test");
        assertEquals(202, submitResponse.statusCode());

        Map submit = convertToMap(submitResponse);
        assertEquals("CREATE_BACKUP", submit.get("operation"));
        assertTrue(submit.containsKey("job-id"));

        Map job = waitForJob((String) submit.get("job-id"));
        assertEquals("SUCCEEDED", job.get("status"));
        assertEquals(200, job.get(HTTP_STATUS));
        Map result = (Map) job.get(RESULT);
        assertEquals("FULL", result.get("backup-type"));
        assertEquals("test", result.get("user"));
        assertEquals("abc", result.get("description"));
        assertEquals("new-backup", result.get("backup-name"));
    }

    @Test
    public void test_getBackupJob_unknownJobId() {
        server = buildServer("--port=0", "--empty");

        HttpResponse<InputStream> jobResponse =
                makeAuthGETCallWithPath(server, "$/backups/jobs/unknown-job-id", "test");
        assertEquals(404, jobResponse.statusCode());

        Map responseMap = convertToMap(jobResponse);
        assertEquals("Unknown backup job id: unknown-job-id", responseMap.get("error"));
    }

    @Test
    public void test_listBackups_emptyGraph() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthGETCallWithPath(server, "$/backups/list", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
    }

    @Test
    @SuppressWarnings("rawtypes")
    public void test_listDatasets() {
        // given
        server = buildServer("--port=0", MEM, "/ds");
        // when
        HttpResponse<InputStream> listDatasetsResponse =
                makeAuthGETCallWithPath(server, "$/backups/datasets/list", "test");
        // then
        assertEquals(200, listDatasetsResponse.statusCode());
        Map responseMap = convertToMap(listDatasetsResponse);
        assertEquals(List.of("ds"), responseMap.get("datasets"));
    }

    @Test
    public void givenUserWithWrongRoles_whenListBackups_thenForbidden() throws IOException {
        verifyForbidden(tokenWithUserRoleOnly(),
                           "$/backups/list", "GET", "requires roles");
    }

    @Test
    public void givenUserWithWrongRoles_whenListDatasets_thenForbidden() throws IOException {
        verifyForbidden(tokenWithUserRoleOnly(),
                           "$/backups/datasets/list", "GET", "requires roles");
    }


    @Test
    public void test_details_emptyGraph() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createResponse = makeAuthPOSTCallWithPath(server, "$/backups/create/", "test");
        //debug(createResponse);
        assertDoesNotThrow(() -> {
            ObjectMapper objectMapper = new ObjectMapper();
            JsonNode rootNode = objectMapper.readTree(createResponse.body());
            String backupIdString = rootNode.path("backup-id").asText();
            HttpResponse<InputStream> createBackupResponse =
                    makeAuthGETCallWithPath(server, "$/backups/details/" + backupIdString, "test");
            // then
            //debug(createBackupResponse);
            assertEquals(200, createBackupResponse.statusCode());
            JsonNode rootBackupNode = objectMapper.readTree(createBackupResponse.body());
            String zipSize = rootBackupNode.path("details").path("zip-size").asText();
            assertFalse(zipSize.isEmpty());
            String zipSizeInBytes = rootBackupNode.path("details").path("zip-size-in-bytes").asText();
            assertFalse(zipSizeInBytes.isEmpty());
        });
    }

    @Test
    public void test_deleteBackup_emptyGraph() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/delete", "test");
        // then
        assertEquals(200, createBackupResponse.statusCode());
    }

    @Test
    public void givenWrongRoles_whenDeletingBackup_thenForbidden() throws IOException {
        verifyForbidden(tokenWithUserRoleOnly(), "$/backups/delete", "POST", "requires roles");
    }

    @Test
    public void givenInsufficientPermissions_whenDeletingBackup_thenForbidden() throws IOException {
        verifyForbidden(tokenWithBackupReadPermission(), "$/backups/delete", "POST", "requires permissions");
    }

    @Test
    public void givenInsufficientPermissions_whenDeletingBackupById_thenForbidden() throws IOException {
        verifyForbidden(tokenWithBackupReadPermission(), "$/backups/delete/1", "POST", "requires permissions");
    }

    @Test
    public void test_restoreBackup_emptyGraph_no_arg() {
        // given
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/create/", "test");
        HttpResponse<InputStream> createRestoreResponse = makeAuthPOSTCallWithPath(server, "$/backups/restore", "test");
        // then
        //debug(createBackupResponse);
        //debug(createRestoreResponse);
        assertEquals(200, createBackupResponse.statusCode());
        assertEquals(200, createRestoreResponse.statusCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void test_restoreBackup_emptyGraph(boolean staleBackupExists) throws IOException {
        // given
        if (staleBackupExists) {
            Files.writeString(backupDirectory.resolve("1.zip.enc"), "stale, encrypted archive");
        }
        server = buildServer("--port=0", "--empty");
        HttpResponse<InputStream> backupResponse = makeAuthPOSTCallWithPath(server, "$/backups/create", "test");
        assertEquals(200, backupResponse.statusCode(), () -> convertToJSON(backupResponse));
        String backupId = convertToMap(backupResponse).get("backup-id").toString();
        assertTrue(Files.isRegularFile(backupDirectory.resolve(backupId + ".zip")));
        if (staleBackupExists) {
            assertNotEquals("1", backupId, "The backup created by this test must not reuse the stale archive");
        }
        // when
        HttpResponse<InputStream> createBackupResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/restore/" + backupId, "test");
        // then
        //debug(createBackupResponse);
        assertEquals(200, createBackupResponse.statusCode(), () -> convertToJSON(createBackupResponse));
        assertEquals(backupDirectory.resolve(backupId).toString(), convertToMap(createBackupResponse).get("restorePath"));
    }

    @Test
    public void givenWrongRoles_whenRestoreBackup_thenForbidden() throws IOException {
        verifyForbidden(tokenWithUserRoleOnly(), "$/backups/restore", "POST", "requires roles");
    }

    @Test
    public void givenInsufficientPermissions_whenRestoreBackup_thenForbidden() throws IOException {
        verifyForbidden(tokenWithBackupReadPermission(), "$/backups/restore", "POST", "requires permissions");
    }

    @Test
    public void givenInsufficientPermissions_whenRestoreSpecificBackup_thenForbidden() throws IOException {
        verifyForbidden(tokenWithBackupReadPermission(), "$/backups/restore/1", "POST", "requires permissions");
    }

    @Test
    public void givenInsufficientPermissions_whenCreatingNamedBackup_thenForbidden() throws IOException {
        verifyForbidden(tokenWithBackupReadPermission(), "$/backups/create/new-backup", "POST",
                           "requires permissions");
    }

    @Test
    public void test_restoreBackup_async_emptyGraph() {
        server = buildServer("--port=0", "--empty");

        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/create/", "test");
        assertEquals(200, createBackupResponse.statusCode());

        HttpResponse<InputStream> submitResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/restore?async=true", "test");
        assertEquals(202, submitResponse.statusCode());

        Map submit = convertToMap(submitResponse);
        assertEquals("RESTORE_BACKUP", submit.get("operation"));
        Map job = waitForJob((String) submit.get("job-id"));
        assertEquals("SUCCEEDED", job.get("status"));
        assertEquals(200, job.get(HTTP_STATUS));
        Map result = (Map) job.get(RESULT);
        assertEquals("test", result.get("user"));
        assertEquals("FULL", result.get("backup-type"));
        assertTrue(result.containsKey("restorePath"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void test_listBackupJobs_containsSubmittedJob() {
        server = buildServer("--port=0", "--empty");

        HttpResponse<InputStream> submitResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/create?async=true", "test");
        assertEquals(202, submitResponse.statusCode());

        Map submit = convertToMap(submitResponse);
        HttpResponse<InputStream> jobsResponse =
                makeAuthGETCallWithPath(server, "$/backups/jobs", "test");
        assertEquals(200, jobsResponse.statusCode());

        Map jobsMap = convertToMap(jobsResponse);
        List<Map<String, Object>> jobs = (List<Map<String, Object>>) jobsMap.get("jobs");
        assertTrue(jobs.stream().anyMatch(job -> submit.get("job-id").equals(job.get("job-id"))));
        assertEquals("SUCCEEDED", waitForJob((String) submit.get("job-id")).get("status"),
                     "The async job must finish before its test backup directory is released");
    }

    @Test
    public void test_createBackup_error() {
        // given
        testModule = new FMod_BackupData_Null();
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/create", "test");
        // then
//        debug(createBackupResponse);
        assertEquals(500, createBackupResponse.statusCode());
    }


    @Test
    public void test_listBackups_error() {
        // given
        testModule = new FMod_BackupData_Null();
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthGETCallWithPath(server, "$/backups/list", "test");
        // then
//        debug(createBackupResponse);
        assertEquals(500, createBackupResponse.statusCode());
    }

    @Test
    public void test_listDatasets_error() {
        // given
        testModule = new FMod_BackupData_Null();
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> listDatasetsResponse =
                makeAuthGETCallWithPath(server, "$/backups/datasets/list", "test");
        // then
        assertEquals(500, listDatasetsResponse.statusCode());
    }

    @Test
    public void test_deleteBackup_error() {
        // given
        testModule = new FMod_BackupData_Null();
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/delete", "test");
        // then
//        debug(createBackupResponse);
        assertEquals(500, createBackupResponse.statusCode());
    }

    @Test
    public void givenMissingBackup_whenRestoreBackup_thenFailsWithoutRollbackPoint() throws IOException {
        // given
        server = buildServer("--port=0", MEM, "/ds");
        List<String> before = backupDirectoryEntries();
        // when
        HttpResponse<InputStream> restoreResponse = makeAuthPOSTCallWithPath(server, "$/backups/restore/42", "test");
        // then
        assertEquals(200, restoreResponse.statusCode());
        Map result = convertToMap(restoreResponse);
        assertEquals(false, result.get(SUCCESS), () -> GOT + result);
        assertEquals(false, result.get(BACKUP_SUCCESS), () -> GOT + result);
        assertTrue(result.get("reason").toString().contains("no rollback point was taken"), () -> GOT + result);
        assertFalse(result.containsKey(ROLLBACK_POINT_BACKUP_ID));
        assertEquals(before, backupDirectoryEntries(), "No rollback point backup may be written");
        assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
    }

    @Test
    public void givenMissingBackup_whenRestoreBackupAsync_thenJobResultReportsFailureWithoutRollbackPoint()
            throws IOException {
        // given
        server = buildServer("--port=0", MEM, "/ds");
        List<String> before = backupDirectoryEntries();
        // when
        HttpResponse<InputStream> submitResponse =
                makeAuthPOSTCallWithPath(server, "$/backups/restore/42?async=true", "test");
        assertEquals(202, submitResponse.statusCode());
        Map job = waitForJob((String) convertToMap(submitResponse).get("job-id"));
        // then
        // This pins down CURRENT behaviour: a restore that could not start still returns HTTP 200, so its job
        // is reported as SUCCEEDED and only the result says it failed. If that becomes a non-2xx status this test will need to be updated.
        assertEquals("SUCCEEDED", job.get("status"));
        assertEquals(200, job.get(HTTP_STATUS));
        Map result = (Map) job.get(RESULT);
        assertEquals(false, result.get(SUCCESS), () -> GOT + result);
        assertEquals(false, result.get(BACKUP_SUCCESS), () -> GOT + result);
        assertTrue(result.get("reason").toString().contains("no rollback point was taken"), () -> GOT + result);
        assertFalse(result.containsKey(ROLLBACK_POINT_BACKUP_ID));
        assertEquals(before, backupDirectoryEntries(), "No rollback point backup may be written");
    }

    @Test
    public void givenBackupOfRealDataset_whenRestoreBackup_thenRollbackPointTakenAndDatasetRestored()
            throws IOException {
        // given
        // a staged backup "1" of dataset "ds", and a server serving that dataset
        Path tdb = backupDirectory.resolve("1").resolve("ds").resolve("tdb");
        Files.createDirectories(tdb);
        Files.createFile(tdb.resolve("ds_backup.nq.gz"));
        server = buildServer("--port=0", MEM, "/ds");
        // when
        HttpResponse<InputStream> restoreResponse = makeAuthPOSTCallWithPath(server, "$/backups/restore/1", "test");
        // then
        assertEquals(200, restoreResponse.statusCode());
        Map result = convertToMap(restoreResponse);
        assertEquals(true, result.get(SUCCESS), () -> GOT + result);
        assertTrue(result.containsKey(ROLLBACK_POINT_BACKUP_ID), () -> GOT + result);
        assertTrue(((Map) result.get(BACKUP_SUCCESS)).containsKey("ds"), () -> GOT + result);
        Map dataset = (Map) result.get("ds");
        assertEquals(true, ((Map) dataset.get("tdb")).get(SUCCESS), () -> GOT + result);
        // The rollback point covers the one dataset, and is taken before that dataset is restored
        assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
        String rollbackId = result.get(ROLLBACK_POINT_BACKUP_ID).toString();
        assertTrue(Files.exists(backupDirectory.resolve(rollbackId + ".zip"))
                   || Files.isDirectory(backupDirectory.resolve(rollbackId)),
                   "Rollback point backup " + rollbackId + " should have been written");
    }

    private List<String> backupDirectoryEntries() throws IOException {
        try (var entries = Files.list(backupDirectory)) {
            return entries.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    public void test_restoreBackup_error() {
        // given
        testModule = new FMod_BackupData_Null();
        server = buildServer("--port=0", "--empty");
        // when
        HttpResponse<InputStream> createBackupResponse = makeAuthPOSTCallWithPath(server, "$/backups/restore", "test");
        // then
//        debug(createBackupResponse);
        assertEquals(500, createBackupResponse.statusCode());
    }

    /**
     * Debugging method for outputting response to std:out
     *
     * @param response generated response
     */
    @SuppressWarnings("unused")
    private void debug(HttpResponse<InputStream> response) {
        System.out.println(convertToJSON(response));
    }

    /**
     * Obtain the JSON String from the HTTP Response
     *
     * @param response the response returned
     * @return a JSON string
     */
    private String convertToJSON(HttpResponse<InputStream> response) {
        try {
            InputStream inputStream = response.body();
            InputStreamReader reader = new InputStreamReader(inputStream);
            Object jsonObject = OBJECT_MAPPER.readValue(reader, Object.class);
            return OBJECT_MAPPER.writeValueAsString(jsonObject);
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    /**
     * Obtain the JSON String from the HTTP Response
     *
     * @param response the response returned
     * @return a JSON string
     */
    @SuppressWarnings("rawtypes")
    private Map convertToMap(HttpResponse<InputStream> response) {
        try {
            InputStream inputStream = response.body();
            InputStreamReader reader = new InputStreamReader(inputStream);
            return OBJECT_MAPPER.readValue(reader, Map.class);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("rawtypes")
    private Map waitForJob(String jobId) {
        for (int i = 0; i < 20; i++) {
            HttpResponse<InputStream> jobResponse =
                    makeAuthGETCallWithPath(server, "$/backups/jobs/" + jobId, "test");
            assertEquals(200, jobResponse.statusCode());
            Map responseMap = convertToMap(jobResponse);
            Map job = (Map) responseMap.get("job");
            if ("SUCCEEDED".equals(job.get("status")) || "FAILED".equals(job.get("status"))) {
                return job;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Interrupted while waiting for async backup job");
            }
        }
        fail("Timed out waiting for async backup job completion");
        return null;
    }


    /**
     * Extension of the Backup Module for testing purposes. Uses a test instance of actual back up service.
     */
    public static class FMod_BackupData_Test extends FMod_BackupData {

        @Override
        DatasetBackupService getBackupService(DataAccessPointRegistry dapRegistry) {
            return new DatasetBackupService_Test(dapRegistry);
        }
    }

    /**
     * Extension of the Backup Module for testing purposes. Causes a null pointer exception to be thrown.
     */
    public static class FMod_BackupData_Null extends FMod_BackupData {

        @Override
        DatasetBackupService getBackupService(DataAccessPointRegistry dapRegistry) {
            return null;
        }
    }

    /**
     * Extension of the Backup Module for testing purposes. Allows the underlying service to be mocked
     */
    public class FMod_BackupData_Mock extends FMod_BackupData {

        @Override
        DatasetBackupService getBackupService(DataAccessPointRegistry dapRegistry) {
            return mockService;
        }
    }
}
