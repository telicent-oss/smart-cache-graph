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

import io.telicent.core.runtime.*;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.distribution.lifecycle.*;
import io.telicent.smart.cache.distribution.lifecycle.config.DistributionLifecycleConfiguration;
import io.telicent.smart.cache.distribution.lifecycle.DistributionLifecycleState;
import io.telicent.smart.cache.distribution.lifecycle.tracker.DistributionLifecycleTrackerRegistry;
import io.telicent.smart.cache.sources.TelicentHeaders;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.utils.ServletUtils;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.update.*;
import org.apache.kafka.clients.producer.Producer;
import java.util.function.*;

/** Generates the CQRS patch without committing writes to the graph's read model. */
public final class SPARQL_Update_CQRS implements GraphHandler {
    private final String topic;
    private final Producer<String,byte[]> producer;
    private final Consumer<GraphRequest> begin,commit,abort;
    public SPARQL_Update_CQRS(Function<GraphRequest,String> user,String topic,Producer<String,byte[]> producer,
                             Consumer<GraphRequest> begin,Consumer<GraphRequest> commit,Consumer<GraphRequest> abort) {
        this.topic=topic; this.producer=producer; this.begin=begin; this.commit=commit; this.abort=abort;
    }
    Producer<String,byte[]> getProducer() { return producer; }
    @Override public void execute(GraphRequest action) throws java.io.IOException {
        String distribution=action.getRequestHeader(TelicentHeaders.DISTRIBUTION_ID);
        boolean lifecycle=DistributionLifecycleConfiguration.isEnabled();
        if((lifecycle || Configurator.get(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS,Boolean::parseBoolean,false))
                && (distribution==null || distribution.isBlank())) throw new GraphHttpException(400,"Distribution-ID is required");
        if(lifecycle) {
            var tracker=DistributionLifecycleTrackerRegistry.getInstance();
            if(tracker==null || !tracker.isRunning()) throw new GraphHttpException(503,"Distribution Lifecycle is enabled but unable to determine state for distribution " + distribution + " so cannot accept updates against this currently");
            var state=tracker.getStateStore().getLifecycleState(distribution);
            if(state==DistributionLifecycleState.Deleted || state==DistributionLifecycleState.Unregistered) throw new GraphHttpException(400,"Provided Distribution ID " + distribution + " refers to a Distribution in the state " + state + " which is not acceptable for ingest");
        }
        var update=GraphProtocolServlet.parseUpdate(GraphProtocolServlet.updateText(action.getRequest()));
        var base=action.getActiveDSG(); var plugin=DataSecurityPluginLoader.load();
        base.begin(ReadWrite.WRITE);
        try(var authorizer=plugin.prepareGraphAuthorizer(ServletUtils.requestContextFrom(action))) {
            var view=GraphProtocolServlet.authorisedView(plugin,authorizer,action,base);
            var operation=CQRS.startOperation(topic,producer,action,view,begin,commit,abort);
            UpdateExecution.dataset(org.apache.jena.query.DatasetFactory.wrap(operation.dataset())).update(update).context(action.getContext()).execute();
            CQRS.finishOperation(action,operation);
            GraphProtocolServlet.updateSucceeded(action);
        } catch(RuntimeException e) {
            if(abort!=null) abort.accept(action);
            throw e;
        } finally {
            base.abort(); base.end();
        }
    }
}
