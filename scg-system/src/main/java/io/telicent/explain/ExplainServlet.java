package io.telicent.explain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.core.auth.UserAuthorization;
import io.telicent.servlet.auth.jwt.JwtServletConstants;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static io.telicent.utils.ServletUtils.processResponse;

/**
 * Handles {@code POST /$/explain/<dataset>} requests, writing an audit log entry for each
 */
// S1948: Embedded Jetty does not serialise these servlets or replicate their injected service state.
@SuppressWarnings("java:S1948")
public class ExplainServlet extends HttpServlet {

    /**
     * Audit logger, has its own name so that it can be routed separately
     */
    static final Logger AUDIT = LoggerFactory.getLogger("io.telicent.explain.audit");
    private static final Logger LOGGER = LoggerFactory.getLogger(ExplainServlet.class);

    private final String datasetName;
    private final String queryPath;
    private final ExplainService service;

    /**
     * Creates a new servlet
     *
     * @param datasetName Dataset name
     * @param queryPath   Path the dataset is queried at, which users' authorization is decided for, {@code null} if it
     *                    can't be queried
     * @param service     Service
     */
    public ExplainServlet(String datasetName, String queryPath, ExplainService service) {
        this.datasetName = datasetName;
        this.queryPath = queryPath;
        this.service = service;
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) {
        // Record receipt before reading or validating the body, including requests that will be rejected.
        // JSON escapes line breaks, which could otherwise be used to forge entries.
        final String requestId = UUID.randomUUID().toString();
        final ObjectNode audit = auditRecord(requestId, "requested", request);
        AUDIT.info("Explain access: {}", audit.toString());
        try {
            final ExplainRequest explain = ExplainRequest.parse(request.getInputStream());
            audit.put("username", explain.username());
            audit.put("attributesSupplied", explain.attributes() != null);
            if (explain.attributes() != null) {
                audit.set("suppliedAttributes", OBJECT_MAPPER.valueToTree(
                        ExplainService.attributesJson(explain.attributes())));
            }
            audit.set("uris", OBJECT_MAPPER.valueToTree(explain.uris()));
            final ObjectNode result = this.service.explain(explain, (String) request.getAttribute(
                    JwtServletConstants.REQUEST_ATTRIBUTE_RAW_JWT), authorizer());
            // Everything the answer was decided from: who the user was resolved to, the attributes, roles and
            // permissions used, when, each check and what was found for each item
            final ObjectNode outcome = audit.deepCopy();
            outcome.put("event", "answered");
            outcome.set("result", result);
            AUDIT.info("Explain access: {}", outcome);

            processResponse(response, result);
        } catch (JsonProcessingException e) {
            badRequest(response, audit, "Request body is not valid JSON");
        } catch (IllegalArgumentException e) {
            badRequest(response, audit, e.getMessage());
        } catch (IOException e) {
            LOGGER.warn("Failed to read request body", e);
            badRequest(response, audit, "Unable to read request body");
        } catch (RuntimeException e) {
            audit.put("event", "failed");
            audit.put("status", HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            AUDIT.info("Explain access: {}", audit.toString());
            throw e;
        }
    }

    private ObjectNode auditRecord(String requestId, String event, HttpServletRequest request) {
        final ObjectNode audit = OBJECT_MAPPER.createObjectNode();
        audit.put("requestId", requestId);
        audit.put("event", event);
        audit.put("requestedBy", request.getRemoteUser());
        audit.put("dataset", this.datasetName);
        return audit;
    }

    private ExplainService.DatasetAuthorizer authorizer() {
        final ServletContext context = getServletContext();
        return new ExplainService.DatasetAuthorizer() {
            @Override
            public UserAuthorization.Decision decide(Collection<String> roles, Collection<String> permissions) {
                if (queryPath == null) {
                    return new UserAuthorization.Decision(UserAuthorization.Outcome.NOT_EVALUATED,
                                                          List.of("The dataset has no query endpoint"));
                }
                return UserAuthorization.decide(context, queryPath, roles, permissions);
            }

            @Override
            public String path() {
                return queryPath;
            }
        };
    }

    private static void badRequest(HttpServletResponse response, ObjectNode audit, String message) {
        final ObjectNode result = OBJECT_MAPPER.createObjectNode().put("error", message);
        audit.put("event", "failed");
        audit.put("status", HttpServletResponse.SC_BAD_REQUEST);
        audit.set("result", result);
        AUDIT.info("Explain access: {}", audit.toString());
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        processResponse(response, result);
    }
}
