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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TestSmartCacheGraphModules {
    @AfterEach void clear() { System.clearProperty("scg.disable.kafka"); Configurator.reset(); }

    @Test void kafkaCanBeDisabledWithASystemProperty() {
        Configurator.reset();
        assertTrue(SmartCacheGraph.modules().stream().anyMatch(GraphIngestionService.class::isInstance));
        System.setProperty("scg.disable.kafka","true");
        assertTrue(SmartCacheGraph.kafkaDisabled());
        assertTrue(SmartCacheGraph.modules().stream().noneMatch(GraphIngestionService.class::isInstance));
    }
}
