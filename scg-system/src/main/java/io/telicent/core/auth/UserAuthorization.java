package io.telicent.core.auth;

import io.telicent.smart.caches.server.auth.roles.AuthorizationResult;
import io.telicent.smart.caches.server.auth.roles.TelicentAuthorizationEngine;
import jakarta.servlet.ServletContext;

import java.util.Collection;
import java.util.List;

/**
 * Decides whether a user other than the one making the request would be authorized to make a request, from their roles
 * and permissions, with the same policies that their own requests are checked against
 */
public final class UserAuthorization {

    private UserAuthorization() {
    }

    /**
     * Outcome of an authorization decision
     */
    public enum Outcome {
        /** The user would be authorized */
        ALLOWED,
        /** The user would be refused */
        DENIED,
        /** Requests aren't checked against roles and permissions, so the user would not be refused for them */
        NOT_ENFORCED,
        /** The decision couldn't be made */
        NOT_EVALUATED
    }

    /**
     * An authorization decision
     *
     * @param outcome Outcome
     * @param reasons Why, as the user would be told
     */
    public record Decision(Outcome outcome, List<String> reasons) {
    }

    /**
     * Decides whether a user would be authorized to make a request to a path
     *
     * @param context     Servlet context, which holds the policies
     * @param path        Request path, as matched for a real request (servlet path plus path info)
     * @param roles       User's roles, {@code null} if not known
     * @param permissions User's permissions, {@code null} if not known
     * @return Decision
     */
    public static Decision decide(ServletContext context, String path, Collection<String> roles,
                                  Collection<String> permissions) {
        if (!FMod_JwtServletAuth.isAuthorizationEnforced()) {
            return new Decision(Outcome.NOT_ENFORCED, List.of());
        }
        if (roles == null || permissions == null) {
            return new Decision(Outcome.NOT_EVALUATED, List.of());
        }
        if (!(context.getAttribute(TelicentAuthorizationEngine.class.getCanonicalName())
                instanceof ServletAuthorizationEngine engine)) {
            // Requests would be refused too, see TelicentAuthorizationFilter, but that isn't about this user
            return new Decision(Outcome.NOT_EVALUATED, List.of("No authorization engine is configured"));
        }
        final AuthorizationResult result = engine.authorize(path, roles, permissions);
        return switch (result.status()) {
            case ALLOWED -> new Decision(Outcome.ALLOWED, result.reasons());
            case DENIED -> new Decision(Outcome.DENIED, result.reasons());
            // Only for requests that aren't authenticated, or not to a valid path, neither of which apply here
            case NOT_APPLICABLE -> new Decision(Outcome.NOT_EVALUATED, result.reasons());
        };
    }
}
