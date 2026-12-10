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

package io.telicent.utils;

import io.telicent.core.runtime.GraphRequest;
import io.telicent.core.runtime.HttpErrors;
import org.apache.jena.riot.web.HttpNames;

import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class UserUtils {

    private UserUtils() {
        // Static utility class, not intended to be instantiated.
    }

    // "Authorization: Bearer: user:NAME"
    // S8786: Retain the legacy user-header format; the literal user: separates the whitespace and username
    // groups.
    @SuppressWarnings("java:S8786")
    private static final Pattern authHeaderPattern = Pattern.compile("\\s*Bearer\\s+user:(\\S*)\s*");

    /**
     * Given a Http servlet request (in GraphRequest), find the user.
     */
    public static Function<GraphRequest, String> userForRequest() {
        return action ->{
            // Authorization:
            String auser = userFromHTTP(action);
            if ( auser != null )
                return auser;
            return null;
        };
    }

    private static String userFromHTTP(GraphRequest action) {
        // HTTP authentication
        String hUser = action.getRequest().getRemoteUser();
        if ( hUser != null )
            return hUser;

        String authHeader = action.getRequestHeader(HttpNames.hAuthorization);
        if ( authHeader == null || authHeader.isBlank() ) {
            // Deliberately returns null rather than raising a bad-request error: a missing
            // Authorization header means "no user", which callers handle, not a malformed request.
            return null;
        }
        // Format "Bearer user:...."
        // Anchored pattern
        // This will be replaced by JWT authentication and moved to a separate filter for request processing
        Matcher m = authHeaderPattern.matcher(authHeader);
        if ( ! m.matches() )
            HttpErrors.errorBadRequest("Bad Authorization header");
        return m.group(1);
    }

}
