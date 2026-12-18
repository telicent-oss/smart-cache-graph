package io.telicent.core.auth;

import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.attributes.Attribute;
import io.telicent.jena.abac.attributes.ValueTerm;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.core.AttributeStoreCache;
import io.telicent.jena.abac.core.AttributesStoreAuthServer;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.labels.Label;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.servlet.auth.jwt.JwtServletConstants;
import io.telicent.smart.caches.configuration.auth.UserInfo;
import io.telicent.smart.caches.configuration.auth.UserInfoLookup;
import io.telicent.smart.caches.configuration.auth.UserInfoLookupException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class TestUserInfoFilter {

    private UserInfoLookup mockLookup(UserInfo info) throws UserInfoLookupException {
        UserInfoLookup lookup = mock(UserInfoLookup.class);
        when(lookup.lookup(any())).thenReturn(info);
        return lookup;
    }

    private static HttpServletRequest mockRequest(String username) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        if (username != null) {
            when(request.getAttribute(JwtServletConstants.REQUEST_ATTRIBUTE_RAW_JWT)).thenReturn("token");
            when(request.getRemoteUser()).thenReturn(username);
        }
        return request;
    }

    private static AttributeValueSet findAttributes(HttpServletRequest request) {
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(request).setAttribute(eq(UserInfoFilter.ATTR_ABAC_USERNAME), key.capture());
        return new AttributesStoreAuthServer(null).attributes(key.getValue());
    }

    private static HttpServletRequest applyFilter(UserInfoLookup lookup, String username) throws IOException,
            ServletException {
        // Given
        UserInfoFilter filter = new UserInfoFilter(lookup);
        HttpServletRequest request = mockRequest(username);
        HttpServletResponse response = mock(HttpServletResponse.class);
        FilterChain filterChain = mock(FilterChain.class);

        // When
        filter.doFilter(request, response, filterChain);

        // Then
        verify(filterChain, times(1)).doFilter(any(), any());
        return request;
    }

    @Test
    public void givenMinimalUserInfo_whenConvertingToUserAttributes_thenNoAttributes() throws UserInfoLookupException,
            ServletException, IOException {
        // Given
        UserInfo info = UserInfo.builder().preferredName("Mr T. Test").build();
        UserInfoLookup lookup = mockLookup(info);

        // When
        HttpServletRequest request = applyFilter(lookup, "test");

        // Then
        AttributeValueSet attrs = findAttributes(request);
        Assertions.assertNotNull(attrs);
        Assertions.assertTrue(attrs.isEmpty());
    }

    private void verifyMissingAttributes(AttributeValueSet attrs, String... missingAttributes) {
        for (String missing : missingAttributes) {
            Attribute a = Attribute.create(missing);
            Assertions.assertFalse(attrs.hasAttribute(a));
        }
    }

    private void verifyAttributes(AttributeValueSet attrs, Map<String, Object> attributes) {
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            Attribute a = Attribute.create(entry.getKey());
            Assertions.assertTrue(attrs.hasAttribute(a));
            Collection<ValueTerm> values = attrs.get(a);

            if (entry.getValue() instanceof Collection<?> expected) {
                Assertions.assertEquals(expected.size(), values.size());
                List<String> expectedValues = expected.stream().map(Object::toString).sorted().toList();
                List<String> actualValues = values.stream().map(ValueTerm::getString).sorted().toList();
                Assertions.assertEquals(expectedValues, actualValues);
            } else {
                Assertions.assertNotEquals(0, values.size());
                verifyValue(entry.getValue(), values.iterator().next());
            }
        }
    }

    private static void verifyValue(Object expected, ValueTerm actual) {
        if (expected instanceof Boolean b) {
            Assertions.assertEquals(b, actual.getBoolean());
        } else {
            Assertions.assertEquals(expected.toString(), actual.getString());
        }
    }

    @Test
    public void givenBasicUserInfo_whenConvertingToUserAttributes_thenAttributes() throws UserInfoLookupException,
            ServletException, IOException {
        // Given
        Map<String, Object> attributes =
                Map.of("email", "test@example.org", "age", 42, "nationality", "GBR", "active", true);
        UserInfo info = UserInfo.builder().preferredName("Mr T. Test").attributes(attributes).build();
        UserInfoLookup lookup = mockLookup(info);

        // When
        HttpServletRequest request = applyFilter(lookup, "tester");

        // Then
        AttributeValueSet attrs = findAttributes(request);
        Assertions.assertNotNull(attrs);
        Assertions.assertFalse(attrs.isEmpty());
        verifyAttributes(attrs, attributes);
    }

    @Test
    public void givenUserInfoWithListAttribute_whenConvertingToUserAttributes_thenAllAttributesMaterialised() throws
            UserInfoLookupException, ServletException, IOException {
        // Given
        Map<String, Object> attributes =
                Map.of("email", List.of("test@example.org", "test@personal.org"), "age", 42, "nationality",
                       List.of("GBR", "US"), "active", true);
        UserInfo info = UserInfo.builder().preferredName("Mr T. Test").attributes(attributes).build();
        UserInfoLookup lookup = mockLookup(info);

        // When
        HttpServletRequest request = applyFilter(lookup, "tester");

        // Then
        AttributeValueSet attrs = findAttributes(request);
        Assertions.assertNotNull(attrs);
        Assertions.assertFalse(attrs.isEmpty());
        verifyAttributes(attrs, attributes);
    }

    @Test
    public void givenUserInfoWithNonConvertibleAttributes_whenConvertingToUserAttributes_thenAttributesIgnored() throws
            UserInfoLookupException, ServletException, IOException {
        // Given
        Map<String, Object> attributes = Map.of("ignored", new Object());
        UserInfo info = UserInfo.builder().preferredName("Mr T. Test").attributes(attributes).build();
        UserInfoLookup lookup = mockLookup(info);

        // When
        HttpServletRequest request = applyFilter(lookup, "tester");

        // Then
        AttributeValueSet attrs = findAttributes(request);
        Assertions.assertNotNull(attrs);
        Assertions.assertTrue(attrs.isEmpty());
        verifyMissingAttributes(attrs, "ignored");
    }

    @Test
    public void givenUserInfoWithMapAttribute_whenConvertingToUserAttributes_thenAttributesFlattened() throws
            UserInfoLookupException, ServletException, IOException {
        // Given
        Map<String, Object> attributes = Map.of("email", "test@example.org", "employment",
                                                Map.of("company", "Telicent Ltd", "title", "QA Engineer", "department",
                                                       "R&D", "manages", List.of("Adam", "Bob", "Eve")));
        UserInfo info = UserInfo.builder().preferredName("Mr T. Test").attributes(attributes).build();
        UserInfoLookup lookup = mockLookup(info);

        // When
        HttpServletRequest request = applyFilter(lookup, "tester");

        // Then
        AttributeValueSet attrs = findAttributes(request);
        Assertions.assertNotNull(attrs);
        Assertions.assertFalse(attrs.isEmpty());
        Map<String, Object> expected =
                Map.of("email", "test@example.org", "employment.company", "Telicent Ltd", "employment.title",
                       "QA Engineer", "employment.department", "R&D", "employment.manages",
                       List.of("Adam", "Bob", "Eve"));
        verifyAttributes(attrs, expected);
    }

    @Test
    public void givenNonRetrievableUserInfo_whenFiltering_thenNoAttributes() throws UserInfoLookupException,
            ServletException, IOException {
        // Given
        UserInfoLookup lookup = mock(UserInfoLookup.class);
        when(lookup.lookup(any())).thenThrow(new UserInfoLookupException("failed"));

        // When
        HttpServletRequest request = applyFilter(lookup, "test");

        // Then
        AttributeValueSet attrs = findAttributes(request);
        Assertions.assertTrue(attrs.isEmpty());
    }

    @Test
    public void givenUsersWithSameUsername_whenFiltering_thenEachKeepsTheirOwnAttributes() throws Exception {
        // Given
        UserInfoLookup lookup = mock(UserInfoLookup.class);
        when(lookup.lookup("a")).thenReturn(UserInfo.builder().attributes(Map.of("clearance", "TS")).build());
        when(lookup.lookup("b")).thenReturn(UserInfo.builder().attributes(Map.of("clearance", "O")).build());
        when(lookup.lookup("c")).thenThrow(new UserInfoLookupException("failed"));
        UserInfoFilter filter = new UserInfoFilter(lookup);

        // When
        List<HttpServletRequest> requests = new ArrayList<>();
        for (String token : List.of("a", "b", "c")) {
            HttpServletRequest request = mockRequest("sam");
            when(request.getAttribute(JwtServletConstants.REQUEST_ATTRIBUTE_RAW_JWT)).thenReturn(token);
            filter.doFilter(request, mock(HttpServletResponse.class), mock(FilterChain.class));
            requests.add(request);
        }

        // Then
        verifyAttributes(findAttributes(requests.get(0)), Map.of("clearance", "TS"));
        verifyAttributes(findAttributes(requests.get(1)), Map.of("clearance", "O"));
        Assertions.assertTrue(findAttributes(requests.get(2)).isEmpty());
        Assertions.assertNull(new AttributesStoreAuthServer(null).attributes("sam"));
    }

    @Test
    public void givenNoAuthentication_whenFiltering_thenNoAttributes() throws ServletException, IOException {
        // Given
        UserInfoLookup lookup = mock(UserInfoLookup.class);

        // When
        HttpServletRequest request = applyFilter(lookup, null);

        // Then
        verify(request, never()).setAttribute(eq(UserInfo.class.getCanonicalName()), any());
    }

    @Test
    public void givenFailsOnCloseLookup_whenDestroyingFilter_thenOk() throws IOException {
        // Given
        UserInfoLookup lookup = mock(UserInfoLookup.class);
        doThrow(new RuntimeException("failed")).when(lookup).close();

        // When and Then
        UserInfoFilter filter = new UserInfoFilter(lookup);
        filter.destroy();
    }

    @Test
    public void givenDatasetAtRoot_whenMatchingPaths_thenAllPathsMatch() {
        Assertions.assertTrue(UserInfoFilter.isFor("/", "/"));
        Assertions.assertTrue(UserInfoFilter.isFor("/query", "/"));
        Assertions.assertTrue(UserInfoFilter.isFor("/a/b", "/"));
    }

    @Test
    public void givenNamedDataset_whenMatchingPaths_thenOnlyItsPathsMatch() {
        Assertions.assertTrue(UserInfoFilter.isFor("/ds", "/ds"));
        Assertions.assertTrue(UserInfoFilter.isFor("/ds/query", "/ds"));
        Assertions.assertFalse(UserInfoFilter.isFor("/ds2/query", "/ds"));
        Assertions.assertFalse(UserInfoFilter.isFor("/other", "/ds"));
    }

    @Test
    public void givenWrappedAbacDataset_whenFindingAttributesStore_thenFound() {
        // Given
        AttributesStoreLocal local = new AttributesStoreLocal();
        DatasetGraph abac = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(), null,
                                              Labels.createLabelsStoreMem(), Label.fromText("!"), local);
        DatasetGraph wrapped = new DatasetGraphWrapper(new DatasetGraphWrapper(abac));

        // When and Then
        Assertions.assertSame(local, UserInfoFilter.attributesStore(abac).orElseThrow());
        Assertions.assertSame(local, UserInfoFilter.attributesStore(wrapped).orElseThrow());
    }

    @Test
    public void givenNonAbacDataset_whenFindingAttributesStore_thenEmpty() {
        DatasetGraph plain = DatasetGraphFactory.createTxnMem();
        Assertions.assertTrue(UserInfoFilter.attributesStore(plain).isEmpty());
        Assertions.assertTrue(UserInfoFilter.attributesStore(new DatasetGraphWrapper(plain)).isEmpty());
        Assertions.assertTrue(UserInfoFilter.attributesStore(null).isEmpty());
    }

    @Test
    public void givenAttributeStores_whenCheckingForAuthServer_thenCachedAuthServerStoresRecognised() {
        AttributesStoreAuthServer authServer = new AttributesStoreAuthServer(null);
        AttributesStoreLocal local = new AttributesStoreLocal();
        Duration ttl = Duration.ofMinutes(1);

        Assertions.assertTrue(UserInfoFilter.isAuthServer(authServer));
        Assertions.assertTrue(UserInfoFilter.isAuthServer(new AttributeStoreCache(authServer, ttl, ttl)));
        Assertions.assertTrue(UserInfoFilter.isAuthServer(
                new AttributeStoreCache(new AttributeStoreCache(authServer, ttl, ttl), ttl, ttl)));
        Assertions.assertFalse(UserInfoFilter.isAuthServer(local));
        Assertions.assertFalse(UserInfoFilter.isAuthServer(new AttributeStoreCache(local, ttl, ttl)));
        Assertions.assertFalse(UserInfoFilter.isAuthServer(null));
    }
}
