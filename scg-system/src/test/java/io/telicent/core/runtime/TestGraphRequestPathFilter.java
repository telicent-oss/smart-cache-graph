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

package io.telicent.core.runtime;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestGraphRequestPathFilter {

    @ParameterizedTest
    @ValueSource(strings = { "/", "/ds", "/ds/query", "/$/ping", "/$/stats", "/backups/list", "/ds/access/triples",
                             "/$/compact/ds", "/a.b/c..d/.e", "/%41bc" })
    void givenNormalPath_thenAccepted(String path) {
        assertTrue(GraphRequestPathFilter.isNormalPath(path), path);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "ds", "/$/stats/../backups/list", "/$/stats/%2e%2e/backups/list",
                             "/$/stats/%2E%2E/backups/list", "/$/stats/..%2fbackups/list",
                             "/$/stats/.%2e/backups/list", "/$/stats//../backups/list",
                             "/$/stats/x/../../backups/list", "/$/stats/../compactall", "/$/stats/..",
                             "/$/stats/.", "/./ds", "/ds//query", "/$/stats/..;/backups", "/ds;x=1/query",
                             "/$/stats/..%5cbackups", "/$/stats\\..\\backups", "/ds%00", "/ds%3bx/query",
                             "/ds%2Fquery" })
    void givenAmbiguousPath_thenRejected(String path) {
        assertFalse(GraphRequestPathFilter.isNormalPath(path), path);
    }
}
