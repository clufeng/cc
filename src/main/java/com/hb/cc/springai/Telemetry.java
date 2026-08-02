package com.hb.cc.springai;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.logging.LoggingSpanExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * OpenTelemetry bootstrap for the Spring AI agent.
 *
 * <p>Initializes a {@link SdkTracerProvider} with:
 * <ul>
 *   <li><b>OTLP gRPC exporter</b> — sends spans to a collector
 *       (Jaeger, Grafana Tempo, etc.) at {@code OTEL_EXPORTER_OTLP_ENDPOINT}
 *       (default {@code http://localhost:4317}).</li>
 *   <li><b>Logging exporter</b> — prints spans to {@code java.util.logging}
 *       when {@code OTEL_CONSOLE_EXPORT=true}.</li>
 * </ul>
 *
 * <p>Usage:
 * <pre>
 * Telemetry.init();           // at startup
 * Tracer tracer = Telemetry.tracer();
 * // ... create spans ...
 * Telemetry.shutdown();       // at exit
 * </pre>
 *
 * <p>Environment variables:
 * <ul>
 *   <li>{@code OTEL_SERVICE_NAME} — service name (default: {@code springai-agent})</li>
 *   <li>{@code OTEL_EXPORTER_OTLP_ENDPOINT} — OTLP gRPC endpoint</li>
 *   <li>{@code OTEL_CONSOLE_EXPORT} — set to {@code true} to also log spans to console</li>
 *   <li>{@code OTEL_TRACES_SAMPLER_ARG} — sampling ratio 0.0–1.0 (default: 1.0 = always)</li>
 *   <li>{@code LANGFUSE_PUBLIC_KEY} — Langfuse public key (enables Langfuse OTLP HTTP export)</li>
 *   <li>{@code LANGFUSE_SECRET_KEY} — Langfuse secret key</li>
 *   <li>{@code LANGFUSE_HOST} — Langfuse host (default: {@code https://cloud.langfuse.com})</li>
 * </ul>
 */
public final class Telemetry {

    private static final String INSTRUMENTATION_SCOPE = "com.hb.cc.springai";

    private static volatile OpenTelemetrySdk sdk;
    private static volatile Tracer tracer;

    // ─── Semantic-convention attribute keys (GenAI) ───────────────────────
    public static final AttributeKey<String> GEN_AI_SYSTEM =
            AttributeKey.stringKey("gen_ai.system");
    public static final AttributeKey<String> GEN_AI_REQUEST_MODEL =
            AttributeKey.stringKey("gen_ai.request.model");
    public static final AttributeKey<String> GEN_AI_OPERATION_NAME =
            AttributeKey.stringKey("gen_ai.operation.name");
    public static final AttributeKey<String> GEN_AI_TOOL_NAME =
            AttributeKey.stringKey("gen_ai.tool.name");
    public static final AttributeKey<Long> GEN_AI_USAGE_INPUT_TOKENS =
            AttributeKey.longKey("gen_ai.usage.input_tokens");
    public static final AttributeKey<Long> GEN_AI_USAGE_OUTPUT_TOKENS =
            AttributeKey.longKey("gen_ai.usage.output_tokens");
    public static final AttributeKey<Long> AGENT_LOOP_ROUND =
            AttributeKey.longKey("agent.loop.round");
    public static final AttributeKey<Long> AGENT_TOOL_CALL_COUNT =
            AttributeKey.longKey("agent.tool_call_count");

    // ─── Langfuse-specific attribute keys ─────────────────────────────────
    public static final AttributeKey<String> LANGFUSE_SESSION_ID =
            AttributeKey.stringKey("langfuse.session.id");
    public static final AttributeKey<String> LANGFUSE_USER_ID =
            AttributeKey.stringKey("langfuse.user.id");
    public static final AttributeKey<String> LANGFUSE_OBSERVATION_INPUT =
            AttributeKey.stringKey("langfuse.observation.input");
    public static final AttributeKey<String> LANGFUSE_OBSERVATION_OUTPUT =
            AttributeKey.stringKey("langfuse.observation.output");
    public static final AttributeKey<String> LANGFUSE_OBSERVATION_TYPE =
            AttributeKey.stringKey("langfuse.observation.type");

    /** Per-run session id, set on the root span for Langfuse session grouping. */
    private static volatile String sessionId;

    private Telemetry() {}

    /**
     * Initialize the OpenTelemetry SDK. Safe to call multiple times;
     * subsequent calls are no-ops.
     *
     * <p>When {@code LANGFUSE_PUBLIC_KEY} and {@code LANGFUSE_SECRET_KEY}
     * are set, spans are exported to Langfuse via OTLP HTTP. Otherwise
     * falls back to the gRPC exporter at {@code OTEL_EXPORTER_OTLP_ENDPOINT}.
     */
    public static synchronized void init() {
        if (sdk != null) return;

        String serviceName = env("OTEL_SERVICE_NAME", "springai-agent");
        boolean consoleExport = Boolean.parseBoolean(env("OTEL_CONSOLE_EXPORT", "false"));
        double sampleRatio = parseDouble(env("OTEL_TRACES_SAMPLER_ARG", "1.0"), 1.0);

        // Langfuse configuration
        String langfusePublicKey = env("LANGFUSE_PUBLIC_KEY", "");
        String langfuseSecretKey = env("LANGFUSE_SECRET_KEY", "");
        String langfuseHost = env("LANGFUSE_HOST", "https://cloud.langfuse.com");
        boolean langfuseEnabled = !langfusePublicKey.isBlank() && !langfuseSecretKey.isBlank();

        Resource resource = Resource.getDefault().merge(
                Resource.create(Attributes.of(
                        AttributeKey.stringKey("service.name"), serviceName,
                        AttributeKey.stringKey("service.version"), "0.1.0"
                )));

        List<SpanExporter> exporters = new ArrayList<>();

        if (langfuseEnabled) {
            // Langfuse: OTLP HTTP exporter with Basic Auth
            String auth = Base64.getEncoder().encodeToString(
                    (langfusePublicKey + ":" + langfuseSecretKey)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String otlpUrl = langfuseHost.replaceAll("/+$", "") + "/api/public/otel/v1/traces";

            OtlpHttpSpanExporter langfuseExporter = OtlpHttpSpanExporter.builder()
                    .setEndpoint(otlpUrl)
                    .addHeader("Authorization", "Basic " + auth)
                    .addHeader("x-langfuse-ingestion-version", "4")
                    .setTimeout(Duration.ofSeconds(15))
                    .build();
            exporters.add(langfuseExporter);
            System.out.println("[Telemetry] Langfuse OTLP HTTP export enabled — " + otlpUrl);
        } else {
            // Fallback: OTLP gRPC exporter (Jaeger, Grafana Tempo, etc.)
            String otlpEndpoint = env("OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
            OtlpGrpcSpanExporter otlpExporter = OtlpGrpcSpanExporter.builder()
                    .setEndpoint(otlpEndpoint)
                    .setTimeout(Duration.ofSeconds(10))
                    .build();
            exporters.add(otlpExporter);
            System.out.println("[Telemetry] OTLP gRPC export — " + otlpEndpoint);
        }

        // Console logging exporter (optional, for local development)
        if (consoleExport) {
            exporters.add(LoggingSpanExporter.create());
        }

        MultiSpanExporter multiExporter = new MultiSpanExporter(exporters.toArray(new SpanExporter[0]));

        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .setResource(resource)
                .setSampler(Sampler.traceIdRatioBased(sampleRatio))
                // SimpleSpanProcessor: export each span immediately on end (no batching delay)
                .addSpanProcessor(SimpleSpanProcessor.create(multiExporter))
                .build();

        sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .build();
        tracer = sdk.getTracer(INSTRUMENTATION_SCOPE, "0.1.0");

        System.out.println("[Telemetry] OpenTelemetry initialized — service="
                + serviceName + (langfuseEnabled ? ", backend=Langfuse" : "")
                + (consoleExport ? ", console=ON" : ""));
    }

    /** Returns (or creates) a per-process session id for Langfuse session grouping. */
    public static String sessionId() {
        if (sessionId == null) {
            synchronized (Telemetry.class) {
                if (sessionId == null) {
                    sessionId = UUID.randomUUID().toString();
                }
            }
        }
        return sessionId;
    }

    /** Returns the global {@link Tracer}. Initializes if needed. */
    public static Tracer tracer() {
        if (tracer == null) init();
        return tracer;
    }

    /** Returns the global {@link OpenTelemetry} instance. */
    public static OpenTelemetry get() {
        if (sdk == null) init();
        return sdk;
    }

    /** Gracefully flush and shut down the SDK. */
    public static synchronized void shutdown() {
        if (sdk != null) {
            sdk.getSdkTracerProvider().shutdown();
            sdk = null;
            tracer = null;
            System.out.println("[Telemetry] OpenTelemetry shut down.");
        }
    }

    // ─── Convenience span helpers ─────────────────────────────────────────

    /** Start a new span with the given name and kind, parented to the current context. */
    public static Span startSpan(String name, SpanKind kind, Attributes attrs) {
        var builder = tracer().spanBuilder(name)
                .setSpanKind(kind)
                .setParent(Context.current());
        if (attrs != null) {
            builder.setAllAttributes(attrs);
        }
        return builder.startSpan();
    }

    /** Record an error on a span and set status to ERROR. */
    public static void recordError(Span span, Throwable t) {
        span.setStatus(StatusCode.ERROR, t.getMessage());
        span.recordException(t);
    }

    // ─── Internal ─────────────────────────────────────────────────────────

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v != null && !v.isBlank()) ? v : fallback;
    }

    private static double parseDouble(String s, double fallback) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * Fan-out exporter that delegates to multiple downstream exporters.
     */
    private static final class MultiSpanExporter implements SpanExporter {
        private final SpanExporter[] delegates;

        MultiSpanExporter(SpanExporter[] delegates) {
            this.delegates = delegates;
        }

        @Override
        public io.opentelemetry.sdk.common.CompletableResultCode export(
                java.util.Collection<io.opentelemetry.sdk.trace.data.SpanData> spans) {
            List<io.opentelemetry.sdk.common.CompletableResultCode> results = new ArrayList<>();
            for (SpanExporter d : delegates) {
                results.add(d.export(spans));
            }
            return io.opentelemetry.sdk.common.CompletableResultCode.ofAll(results);
        }

        @Override
        public io.opentelemetry.sdk.common.CompletableResultCode flush() {
            List<io.opentelemetry.sdk.common.CompletableResultCode> results = new ArrayList<>();
            for (SpanExporter d : delegates) {
                results.add(d.flush());
            }
            return io.opentelemetry.sdk.common.CompletableResultCode.ofAll(results);
        }

        @Override
        public io.opentelemetry.sdk.common.CompletableResultCode shutdown() {
            List<io.opentelemetry.sdk.common.CompletableResultCode> results = new ArrayList<>();
            for (SpanExporter d : delegates) {
                results.add(d.shutdown());
            }
            return io.opentelemetry.sdk.common.CompletableResultCode.ofAll(results);
        }
    }
}
