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

public final class HttpErrors {
    private HttpErrors() {}
    public static void error(int status, String message) { throw new GraphHttpException(status, message); }
    public static void errorBadRequest(String message) { error(400,message); }
    public static void errorOccurred(String message) { error(500,message); }
    public static void errorOccurred(String message, Throwable cause) { throw new GraphHttpException(500,message); }
}
