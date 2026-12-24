package io.pinecone.configs;

import io.pinecone.proto.QueryResponse;
import io.pinecone.proto.UpsertResponse;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Checks that {@link ResponseMetadataInterceptor#accessor(Class, String)} resolves each accessor once and then
 * serves it, present or absent, from its cache, so the per-call reflection and the {@code NoSuchMethodException}
 * thrown for an accessor a response type does not declare do not recur on every data-plane call.
 */
public class ResponseMetadataInterceptorCacheTest {

    @Test
    public void presentMethodIsResolvedOnceAndMemoized() {
        Method first = ResponseMetadataInterceptor.accessor(UpsertResponse.class, "getUpsertedCount");
        Method second = ResponseMetadataInterceptor.accessor(UpsertResponse.class, "getUpsertedCount");

        assertNotNull(first, "UpsertResponse declares getUpsertedCount()");
        // Same cached instance both times: a second call does not run Class.getMethod again.
        assertSame(first, second);
    }

    @Test
    public void absentMethodIsCachedAsNullWithoutReThrowing() {
        // UpsertResponse carries an upserted count but no usage or matched-records fields, so these accessors
        // are absent. The first lookup catches NoSuchMethodException; later lookups must return null from the
        // cache rather than throwing again.
        assertNull(ResponseMetadataInterceptor.accessor(UpsertResponse.class, "hasUsage"));
        assertNull(ResponseMetadataInterceptor.accessor(UpsertResponse.class, "hasUsage"));
        assertNull(ResponseMetadataInterceptor.accessor(UpsertResponse.class, "hasMatchedRecords"));

        // QueryResponse is the mirror image: usage present, upserted count absent.
        assertNotNull(ResponseMetadataInterceptor.accessor(QueryResponse.class, "hasUsage"));
        assertNull(ResponseMetadataInterceptor.accessor(QueryResponse.class, "getUpsertedCount"));
    }

    @Test
    public void lookupsAreKeyedByBothTypeAndName() {
        Method upsertCount = ResponseMetadataInterceptor.accessor(UpsertResponse.class, "getUpsertedCount");
        Method queryNamespace = ResponseMetadataInterceptor.accessor(QueryResponse.class, "getNamespace");

        assertNotNull(upsertCount);
        assertNotNull(queryNamespace);
        // A per-type, per-name cache: the UpsertResponse entry does not shadow the QueryResponse one.
        assertSame(queryNamespace, ResponseMetadataInterceptor.accessor(QueryResponse.class, "getNamespace"));
    }
}
