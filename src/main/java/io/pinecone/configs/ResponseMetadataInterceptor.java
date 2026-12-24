package io.pinecone.configs;

import io.grpc.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * gRPC interceptor that builds a {@link ResponseMetadata} for each upsert, query, fetch, fetch-by-metadata, update,
 * delete and list call and passes it to a {@link ResponseMetadataListener}.
 *
 * <p>The client installs it on index connections when you set a listener with
 * {@link io.pinecone.clients.Pinecone.Builder#withResponseMetadataListener
 * Pinecone.Builder.withResponseMetadataListener}, so you don't create one yourself. You
 * would construct it only to attach the same reporting to a gRPC stub you build on your own channel. Such a stub
 * must also send your API key in the {@code api-key} header.
 *
 * <pre>{@code
 * ResponseMetadataInterceptor interceptor = new ResponseMetadataInterceptor(
 *     metadata -> System.out.println(metadata),
 *     "product-catalog",
 *     "product-catalog-abc123.svc.aped-4627-b74a.pinecone.io");
 * Metadata apiKeyHeader = new Metadata();
 * apiKeyHeader.put(Metadata.Key.of("api-key", Metadata.ASCII_STRING_MARSHALLER), System.getenv("PINECONE_API_KEY"));
 * VectorServiceGrpc.VectorServiceBlockingStub stub = VectorServiceGrpc.newBlockingStub(channel)
 *     .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(apiKeyHeader), interceptor);
 * }</pre>
 */
public class ResponseMetadataInterceptor implements ClientInterceptor {

    private static final Logger logger = LoggerFactory.getLogger(ResponseMetadataInterceptor.class);

    private static final Metadata.Key<String> RESPONSE_DURATION_KEY =
            Metadata.Key.of("x-pinecone-response-duration-ms", Metadata.ASCII_STRING_MARSHALLER);

    // Operations to track (matches VectorService RPC method names)
    private static final Set<String> TRACKED_OPERATIONS = new HashSet<>(Arrays.asList(
            "Upsert", "Query", "Fetch", "FetchByMetadata", "Update", "Delete", "List"
    ));

    // The request namespace and the response metric fields are read by reflection, because the tracked request
    // and response types share these accessors by name but not through a common interface. Each tracked response
    // type declares only the accessors for the fields it carries (an UpsertResponse has getUpsertedCount but no
    // hasUsage; a QueryResponse the reverse), so a plain getMethod call on the others raises NoSuchMethodException.
    // Resolving an accessor, and catching that exception when a type does not declare it, is done once per message
    // class and cached here, so a high call rate does not repeat the lookup or re-throw the exception every call.
    private static final ConcurrentMap<Class<?>, ConcurrentMap<String, Method>> ACCESSOR_CACHE =
            new ConcurrentHashMap<>();

    // Cached in place of null for "this class declares no such method", because ConcurrentHashMap forbids null
    // values. A real method that every class has; used only as a marker and never invoked.
    private static final Method NO_SUCH_METHOD = sentinelMethod();

    private static Method sentinelMethod() {
        try {
            return Object.class.getMethod("hashCode");
        } catch (NoSuchMethodException e) {
            throw new AssertionError("Object.hashCode() is always present", e);
        }
    }

    // Returns the public no-argument method named methodName on type, or null if type declares none. The lookup
    // and, for an absent method, the NoSuchMethodException both happen once per (type, methodName); afterwards the
    // result comes from ACCESSOR_CACHE. Package-private so the caching can be tested directly.
    static Method accessor(Class<?> type, String methodName) {
        ConcurrentMap<String, Method> byName =
                ACCESSOR_CACHE.computeIfAbsent(type, key -> new ConcurrentHashMap<>());
        Method cached = byName.get(methodName);
        if (cached == null) {
            try {
                cached = type.getMethod(methodName);
            } catch (NoSuchMethodException e) {
                cached = NO_SUCH_METHOD;
            }
            byName.put(methodName, cached);
        }
        return cached == NO_SUCH_METHOD ? null : cached;
    }

    private final ResponseMetadataListener listener;
    private final String indexName;
    private final String serverAddress;

    /**
     * Creates an interceptor that reports calls to {@code listener}, labeled with the given index name and host.
     *
     * @param listener      receives one {@link ResponseMetadata} per tracked call; must not be null
     * @param indexName     the index name to report, such as "product-catalog"
     * @param serverAddress the index host to report
     */
    public ResponseMetadataInterceptor(ResponseMetadataListener listener, String indexName, String serverAddress) {
        this.listener = listener;
        this.indexName = indexName;
        this.serverAddress = serverAddress;
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
            MethodDescriptor<ReqT, RespT> method,
            CallOptions callOptions,
            Channel next) {

        String methodName = method.getBareMethodName();

        // Only intercept tracked operations
        if (!TRACKED_OPERATIONS.contains(methodName)) {
            return next.newCall(method, callOptions);
        }

        final long startTimeNanos = System.nanoTime();
        final String operationName = methodName.toLowerCase();

        return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                next.newCall(method, callOptions)) {

            private volatile String namespace = "";

            @Override
            public void sendMessage(ReqT message) {
                // Extract namespace from request for metrics context
                namespace = extractNamespace(message);
                super.sendMessage(message);
            }

            @Override
            public void start(Listener<RespT> responseListener, Metadata headers) {
                super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(
                        responseListener) {

                    private Metadata initialHeaders;
                    private Integer readUnits;
                    private Integer upsertedCount;
                    private Integer matchedRecords;

                    @Override
                    public void onHeaders(Metadata headers) {
                        // Capture initial headers (some servers send custom headers here)
                        this.initialHeaders = headers;
                        if (logger.isDebugEnabled()) {
                            logger.debug("Initial headers for {}: {}", operationName, headers.keys());
                        }
                        super.onHeaders(headers);
                    }

                    @Override
                    public void onMessage(RespT message) {
                        // Extract response body fields via reflection
                        try {
                            readUnits = extractReadUnits(message);
                            upsertedCount = extractUpsertedCount(message);
                            matchedRecords = extractMatchedRecords(message);
                        } catch (Exception e) {
                            logger.debug("Could not extract response body fields", e);
                        }
                        super.onMessage(message);
                    }

                    @Override
                    public void onClose(Status status, Metadata trailers) {
                        try {
                            long clientDurationMs = (System.nanoTime() - startTimeNanos) / 1_000_000;

                            if (logger.isDebugEnabled()) {
                                logger.debug("Trailing metadata for {}: {}", operationName, trailers.keys());
                            }

                            // Try to extract server duration from trailing metadata first, then initial headers
                            Long serverDurationMs = extractServerDuration(trailers);
                            if (serverDurationMs == null && initialHeaders != null) {
                                serverDurationMs = extractServerDuration(initialHeaders);
                            }

                            // Determine status and error type
                            String statusStr = status.isOk() ? "success" : "error";
                            String errorType = status.isOk() ? null : mapGrpcStatusToErrorType(status.getCode());

                            // Build and emit metadata
                            ResponseMetadata metadata = ResponseMetadata.builder()
                                    .operationName(operationName)
                                    .indexName(indexName)
                                    .namespace(namespace)
                                    .serverAddress(serverAddress)
                                    .clientDurationMs(clientDurationMs)
                                    .serverDurationMs(serverDurationMs)
                                    .status(statusStr)
                                    .grpcStatusCode(status.getCode().name())
                                    .errorType(errorType)
                                    .readUnits(readUnits)
                                    .upsertedCount(upsertedCount)
                                    .matchedRecords(matchedRecords)
                                    .build();

                            invokeListener(metadata);

                        } catch (Exception e) {
                            logger.warn("Error capturing response metadata", e);
                        } finally {
                            super.onClose(status, trailers);
                        }
                    }
                }, headers);
            }
        };
    }

    private Long extractServerDuration(Metadata trailers) {
        String durationHeader = trailers.get(RESPONSE_DURATION_KEY);
        if (durationHeader != null) {
            try {
                return Long.parseLong(durationHeader.trim());
            } catch (NumberFormatException e) {
                logger.warn("Invalid x-pinecone-response-duration-ms header value: {}", durationHeader);
            }
        }
        return null;
    }

    private <T> String extractNamespace(T message) {
        // All tracked request types have a getNamespace() method; some other messages may not.
        Method getNamespace = accessor(message.getClass(), "getNamespace");
        if (getNamespace == null) {
            return "";
        }
        try {
            Object result = getNamespace.invoke(message);
            return result != null ? result.toString() : "";
        } catch (Exception e) {
            logger.debug("Could not extract namespace from request", e);
            return "";
        }
    }

    private <T> Integer extractReadUnits(T message) {
        // Extract read units from QueryResponse, FetchResponse, ListResponse via hasUsage()/getUsage()/getReadUnits()
        Method hasUsage = accessor(message.getClass(), "hasUsage");
        if (hasUsage == null) {
            return null;
        }
        try {
            if (Boolean.TRUE.equals(hasUsage.invoke(message))) {
                Object usage = accessor(message.getClass(), "getUsage").invoke(message);
                Method getReadUnits = accessor(usage.getClass(), "getReadUnits");
                if (getReadUnits != null) {
                    return ((Number) getReadUnits.invoke(usage)).intValue();
                }
            }
        } catch (Exception e) {
            logger.debug("Could not extract read units from response", e);
        }
        return null;
    }

    private <T> Integer extractUpsertedCount(T message) {
        // Extract upserted count from UpsertResponse via getUpsertedCount()
        Method getUpsertedCount = accessor(message.getClass(), "getUpsertedCount");
        if (getUpsertedCount == null) {
            return null;
        }
        try {
            return ((Number) getUpsertedCount.invoke(message)).intValue();
        } catch (Exception e) {
            logger.debug("Could not extract upserted count from response", e);
            return null;
        }
    }

    private <T> Integer extractMatchedRecords(T message) {
        // Extract matched records from UpdateResponse via hasMatchedRecords()/getMatchedRecords()
        Method hasMatchedRecords = accessor(message.getClass(), "hasMatchedRecords");
        if (hasMatchedRecords == null) {
            return null;
        }
        try {
            if (Boolean.TRUE.equals(hasMatchedRecords.invoke(message))) {
                Method getMatchedRecords = accessor(message.getClass(), "getMatchedRecords");
                if (getMatchedRecords != null) {
                    return ((Number) getMatchedRecords.invoke(message)).intValue();
                }
            }
        } catch (Exception e) {
            logger.debug("Could not extract matched records from response", e);
        }
        return null;
    }

    private String mapGrpcStatusToErrorType(Status.Code code) {
        switch (code) {
            case INVALID_ARGUMENT:
            case FAILED_PRECONDITION:
            case OUT_OF_RANGE:
                return "validation";

            case UNAVAILABLE:
            case UNKNOWN:
            case ABORTED:
                return "connection";

            case INTERNAL:
            case DATA_LOSS:
            case UNIMPLEMENTED:
                return "server";

            case RESOURCE_EXHAUSTED:
                return "rate_limit";

            case DEADLINE_EXCEEDED:
            case CANCELLED:
                return "timeout";

            case UNAUTHENTICATED:
            case PERMISSION_DENIED:
                return "auth";

            case NOT_FOUND:
            case ALREADY_EXISTS:
                return "not_found";

            default:
                return "unknown";
        }
    }

    private void invokeListener(ResponseMetadata metadata) {
        try {
            listener.onResponse(metadata);
        } catch (Throwable t) {
            logger.error("Exception in ResponseMetadataListener.onResponse()", t);
        }
    }
}

