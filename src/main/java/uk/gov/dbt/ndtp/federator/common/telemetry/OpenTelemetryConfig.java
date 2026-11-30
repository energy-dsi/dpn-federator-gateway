// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.
package uk.gov.dbt.ndtp.federator.common.telemetry;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.logs.LogRecordProcessor;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Initializes the OpenTelemetry SDK for this JVM (federator-server or federator-client), using
 * the SAME environment-variable convention as the dpn-data-pipelines Python services
 * (otel_logger.py / otel_tracer.py / otel_metrics.py):
 *
 * <pre>
 *   OTEL_EXPORTER_OTLP_ENDPOINT   e.g. http://dpn-otel-collector-health:4317
 *   OTEL_EXPORTER_OTLP_PROTOCOL   grpc | http
 *   OTEL_EXPORTER_OTLP_INSECURE  true | false
 *   OTEL_SERVICE_NAME             (maps to the Python SERVICE_NAME variable)
 *   OTEL_RESOURCE_ATTRIBUTES      e.g. service.version=1.2.3,deployment.environment=development
 *   OTEL_TRACES_SAMPLER            e.g. parentbased_traceidratio
 *   OTEL_TRACES_SAMPLER_ARG        e.g. 0.1
 * </pre>
 *
 * <p><b>OTLP authentication:</b> {@code OTEL_EXPORTER_OTLP_OAUTH_ENABLED} (true|false, default
 * false) attaches an {@code Authorization: Bearer <token>} header to every OTLP HTTP export,
 * fetched via the {@code dpn-service-client} Keycloak client (the same client Redis-gating and
 * Kafka auth already use) - see {@link OtlpOAuthSupport}.
 *
 * <p><b>Legacy env var compatibility:</b> ARCHITECTURE.md's own documented Python config example
 * actually uses non-standard names - {@code SERVICE_NAME}, {@code SERVICE_VERSION},
 * {@code ENVIRONMENT} - instead of the standard OTel autoconfigure names above. If those legacy
 * variables are set and the standard ones are NOT, {@link #applyLegacyEnvVarCompatibility()}
 * translates them automatically, so federator works correctly regardless of which convention the
 * actual deployment uses. Standard OTEL_* variables always take precedence when both are set.
 *
 * <p>This pushes logs and traces directly to the OTel Collector via OTLP - no file volumes to
 * mount. The collector-side fan-out into Kafka (otel-logs/otel-traces/otel-metrics) and
 * everything downstream of that is entirely unchanged by this class; this is purely the
 * "generate and export telemetry" half of the architecture (ARCHITECTURE.md Layer 1).
 *
 * <p>Also registers a JVM shutdown hook that logs at CRITICAL/FATAL severity whenever this
 * process exits, for any reason (graceful shutdown or crash) - per requirement that
 * federator-server/federator-client going down should be logged as critical.
 *
 * <p>Call {@link #initialize()} once, as the very first thing in FederatorServer.main(...) /
 * FederatorClient.main(...), before any logging or gRPC channel/server construction happens.
 */
public final class OpenTelemetryConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpenTelemetryConfig.class);
    private static volatile OpenTelemetry openTelemetry;

    /**
     * Backs {@link #getComponentName()}, which {@link ComponentConverter} reads for the CONSOLE
     * appender's {@code %component} pattern token. A plain static field - NOT a Logback
     * {@code LoggerContext} property (the previous approach via {@code %property{component}}) -
     * because that mechanism turned out to be silently broken for this specific appender chain:
     * {@code io.opentelemetry.instrumentation.logback.mdc.v1_0.OpenTelemetryAppender} ("OTEL_MDC"
     * in logback.xml) rebuilds each event to inject trace_id/span_id before forwarding it
     * downstream, and that rebuild drops the event's {@code LoggerContextVO} snapshot -
     * {@code %property{...}} reads ONLY from that per-event snapshot (falling back to a JVM
     * system property, never to the live, current LoggerContext), so every event that passed
     * through OTEL_MDC rendered "null" regardless of what {@code putProperty(...)} had set.
     * Verified directly: decompiling logback-classic's real {@code PropertyConverter} confirms it
     * never calls {@code context.getProperty(...)}, only
     * {@code event.getLoggerContextVO().getPropertyMap()} then {@code System.getProperty(...)};
     * reproducing the exact production appender chain locally reproduced "component=null" on
     * every line, and removing OTEL_MDC from the chain (or switching to this field + converter,
     * with OTEL_MDC left in) both independently fixed it. A plain static field has no such
     * per-event snapshot to go stale - {@link ComponentConverter} reads it fresh, every time,
     * regardless of which appender(s) touched the event first.
     */
    private static volatile String componentName = "unknown";

    /**
     * Backs {@link #getContainerName()}, which {@link ComponentConverter} reads for the CONSOLE
     * appender's {@code %component} token (rendered as {@code component.name=...}) - this is the
     * Kubernetes Deployment name (e.g. "dpn-federator-client-2"), NOT the OTel service name
     * ("federator-client"/"federator-server") {@link #componentName} holds. This is ALSO the value
     * {@link ComponentNameLogRecordProcessor} stamps as the OTLP "component.name" attribute
     * (visible as log.component in OpenSearch) - kept the same value deliberately, so LAW's
     * component.name and OpenSearch's log.component filter agree, rather than LAW showing the
     * per-instance Deployment name while OpenSearch's dropdown showed only the shared
     * "federator-server"/"federator-client" service name. {@link #componentName} remains the
     * fallback for both. {@link HeartbeatService} no longer sets its own "component.name"
     * key/value pair - {@link ComponentNameLogRecordProcessor} unconditionally re-stamps every
     * record anyway, so that write never reached an exported record and was removed rather than
     * kept as dead code. Resolved by truncating the HOSTNAME
     * env var (which Kubernetes always sets to the pod's name for a Deployment-managed pod, e.g.
     * "dpn-federator-client-2-7d9f8b6c5d-xk2pq") down to the fixed Deployment-name prefix, by
     * dropping its trailing ReplicaSet-hash and pod-hash segments - see
     * {@link #resolveContainerName(String)}. Falls back to {@link #componentName} so local/dev
     * runs and tests without a Kubernetes-shaped HOSTNAME still render something sensible.
     */
    private static volatile String containerName = "unknown";

    static {
        // DSI EDIT (collector-down noise suppression): the OTel SDK's own exporters log via
        // java.util.logging (JUL), NOT SLF4J/Logback - completely separate from our own logging
        // config. ThrottlingLogger logs export failures (collector unreachable, DNS failure,
        // connection refused, timeout, etc.) at SEVERE with the full exception + stack trace on
        // every failed OTLP export attempt. Replace the default console handler on this logger
        // with CollectorUnavailableLogHandler, which swallows the stack trace and emits a single
        // short application-level message via SLF4J instead.
        java.util.logging.Logger otelJulLogger = java.util.logging.Logger.getLogger("io.opentelemetry");
        otelJulLogger.setUseParentHandlers(false);
        for (java.util.logging.Handler existing : otelJulLogger.getHandlers()) {
            otelJulLogger.removeHandler(existing);
        }
        otelJulLogger.addHandler(new CollectorUnavailableLogHandler());
        otelJulLogger.setLevel(java.util.logging.Level.ALL);
    }

    private OpenTelemetryConfig() {}

    /**
     * Equivalent to {@link #initialize(String)} with no known component name - falls back
     * entirely to {@link #resolveComponentName()}'s env/sysprop-based guessing.
     */
    public static synchronized OpenTelemetry initialize() {
        return initialize(null);
    }

    /**
     * @param knownComponentName the caller's own authoritative name for this JVM - e.g.
     *     FederatorServer/FederatorClient pass the exact same literal ("federator-server" /
     *     "federator-client") they already hardcode one line below for
     *     {@code HeartbeatService.start(...)}. Used in preference to
     *     {@link #resolveComponentName()}'s env/sysprop guessing whenever it's a real value -
     *     that guessing depends on OTEL_SERVICE_NAME/OTEL_RESOURCE_ATTRIBUTES being set correctly
     *     in every environment's Helm values, which is exactly the kind of thing that silently
     *     breaks (e.g. a misconfigured chart stringifying a nil value to the literal text
     *     "null"); the caller's own hardcoded literal can't be wrong the same way. Pass null to
     *     fall back to the old env/sysprop-only resolution (e.g. from a context with no single
     *     fixed component name of its own).
     */
    public static synchronized OpenTelemetry initialize(String knownComponentName) {
        if (openTelemetry != null) {
            return openTelemetry;
        }

        // DSI EDIT: translate legacy Python-style env var names to standard OTEL_* ones BEFORE
        // autoconfigure runs, so federator works correctly under either naming convention.
        applyLegacyEnvVarCompatibility();

        // DSI EDIT (component in console logs): resolved and published to the static field
        // ComponentConverter reads (see its Javadoc and componentName's for why NOT a Logback
        // LoggerContext property) - BEFORE the try block below, so stdout logging gets the right
        // "component" regardless of whether OTLP export itself succeeds or falls back to noop.
        String resolvedComponentName = isUsable(knownComponentName) ? knownComponentName : resolveComponentName();
        componentName = resolvedComponentName;
        containerName = resolveContainerName(resolvedComponentName);

        boolean exportingViaOtlp = false;
        try {
            // DSI EDIT (OTLP truststore): trust the OTel Collector's HTTPS OTLP receiver using
            // the same JKS truststore Kafka already trusts brokers with (OTEL_EXPORTER_OTLP_*
            // truststore env vars), rather than the OTel autoconfigure SDK's own PEM-only
            // OTEL_EXPORTER_OTLP_CERTIFICATE support. Null when those env vars are unset, in
            // which case the exporter customizers below are no-ops and autoconfigure's default
            // trust resolution applies unchanged.
            OtlpTruststoreSupport truststore = OtlpTruststoreSupport.resolve();
            // DSI EDIT (OTLP OAuth): authenticate OTLP export with a Bearer token fetched via
            // the same idp.* Keycloak client already used for gRPC auth (see OtlpOAuthSupport).
            // Null when OTEL_EXPORTER_OTLP_OAUTH_ENABLED is unset, in which case the exporter
            // customizers below are no-ops and export remains unauthenticated as it is today.
            OtlpOAuthSupport oauth = OtlpOAuthSupport.resolve();
            AutoConfiguredOpenTelemetrySdk autoConfigured = AutoConfiguredOpenTelemetrySdk.builder()
                    // DSI EDIT (log.component fix): stamp "component.name" onto every emitted
                    // log record so Data Prepper's existing component.name -> log.component
                    // mapping (already proven by the Python pipeline's logs) also fires for
                    // federator-server/federator-client - without editing every log call site.
                    // Uses containerName (the Deployment name, e.g. "dpn-federator-server-2"), NOT
                    // resolvedComponentName ("federator-server"), so OpenSearch's log.component
                    // filter shows the same value as LAW's component.name field, consistent with
                    // how every other DPN pipeline component is named in that same dropdown (e.g.
                    // "consumer-file-extractor", "producer-topic-adaptor-bp-natural-gas") - one
                    // entry per deployed instance, not one shared entry per service type.
                    .addLogRecordProcessorCustomizer((delegate, config) ->
                            LogRecordProcessor.composite(
                                    new ComponentNameLogRecordProcessor(containerName), delegate))
                    .addSpanExporterCustomizer((exporter, config) -> {
                        SpanExporter result = truststore == null ? exporter : truststore.customizeSpanExporter(exporter);
                        return oauth == null ? result : oauth.customizeSpanExporter(result);
                    })
                    .addMetricExporterCustomizer((exporter, config) -> {
                        MetricExporter result = truststore == null ? exporter : truststore.customizeMetricExporter(exporter);
                        return oauth == null ? result : oauth.customizeMetricExporter(result);
                    })
                    .addLogRecordExporterCustomizer((exporter, config) -> {
                        LogRecordExporter result = truststore == null ? exporter : truststore.customizeLogRecordExporter(exporter);
                        return oauth == null ? result : oauth.customizeLogRecordExporter(result);
                    })
                    .build();
            OpenTelemetrySdk sdk = autoConfigured.getOpenTelemetrySdk();
            openTelemetry = sdk;

            // Wires the Logback appender (see logback.xml's "OpenTelemetry" appender) to this SDK
            // instance, so every log event picks up the active span's trace_id/span_id
            // automatically - equivalent to otel_logger.py's OTLPLogExporter usage.
            OpenTelemetryAppender.install(openTelemetry);
            exportingViaOtlp = true;
        } catch (Throwable t) {
            LOGGER.warn("OTel Collector is not available - continuing without OTLP telemetry "
                    + "export. Console/application logging is unaffected.", t);
            openTelemetry = OpenTelemetry.noop();
        }

        // DSI EDIT: any JVM exit (Ctrl+C, container stop, OOM, uncaught fatal error) runs this -
        // ensures "service going down" is always logged at CRITICAL, regardless of cause. This
        // log line itself does NOT require the Collector to be reachable - it goes through the
        // same in-process OtelJsonLayout console path that works independent of OTLP export.
        // Reuses the SAME resolvedComponentName resolved above (so it can't independently
        // re-derive a broken/placeholder value the way a second env-var read could).
        Runtime.getRuntime().addShutdownHook(new Thread(() ->
                CriticalLogUtil.logCritical(LOGGER, resolvedComponentName + " process is shutting down")));

        if (exportingViaOtlp) {
            LOGGER.info("OpenTelemetry SDK initialised; exporting via OTLP per OTEL_* environment variables");
        }
        return openTelemetry;
    }

    /**
     * Reads legacy/Python-style env vars (SERVICE_NAME, SERVICE_VERSION, ENVIRONMENT) if
     * present, and - only when the corresponding standard OTEL_* variable is NOT already set -
     * sets the equivalent system property so autoconfigure picks it up. System properties take
     * precedence over env vars in autoconfigure's resolution order, so this is a safe, additive
     * translation that never overrides an explicitly-set standard variable.
     */
    private static void applyLegacyEnvVarCompatibility() {
        String legacyServiceName = System.getenv("SERVICE_NAME");
        if (legacyServiceName != null && System.getenv("OTEL_SERVICE_NAME") == null) {
            System.setProperty("otel.service.name", legacyServiceName);
            LOGGER.debug("Mapped legacy SERVICE_NAME='{}' to otel.service.name", legacyServiceName);
        }

        String legacyServiceVersion = System.getenv("SERVICE_VERSION");
        String legacyEnvironment = System.getenv("ENVIRONMENT");
        if ((legacyServiceVersion != null || legacyEnvironment != null)
                && System.getenv("OTEL_RESOURCE_ATTRIBUTES") == null) {
            StringBuilder resourceAttributes = new StringBuilder();
            if (legacyServiceVersion != null) {
                resourceAttributes.append("service.version=").append(legacyServiceVersion);
            }
            if (legacyEnvironment != null) {
                if (resourceAttributes.length() > 0) {
                    resourceAttributes.append(",");
                }
                resourceAttributes.append("deployment.environment=").append(legacyEnvironment);
            }
            System.setProperty("otel.resource.attributes", resourceAttributes.toString());
            LOGGER.debug(
                    "Mapped legacy SERVICE_VERSION/ENVIRONMENT to otel.resource.attributes='{}'",
                    resourceAttributes);
        }
    }

    /**
     * Resolves this JVM's component name - "federator-server" or "federator-client" - using the
     * same precedence OtelJsonLayout.resolveServiceName() uses for the resource's service.name:
     * otel.service.name (sys prop) -> OTEL_SERVICE_NAME (env) -> service.name in
     * OTEL_RESOURCE_ATTRIBUTES -> "dpn-federator-gateway". Used both as the "component" shown in
     * every stdout/Log Analytics log line (see {@link #componentName} and {@link ComponentConverter})
     * and as {@link ComponentNameLogRecordProcessor}'s fallback "component.name" OTLP attribute, for
     * the rare record with no instrumentation-scope (logger) name of its own.
     */
    private static String resolveComponentName() {
        String fromSysProp = System.getProperty("otel.service.name");
        if (isUsable(fromSysProp)) {
            return fromSysProp;
        }
        String fromEnv = System.getenv("OTEL_SERVICE_NAME");
        if (isUsable(fromEnv)) {
            return fromEnv;
        }
        String raw = System.getProperty("otel.resource.attributes");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("OTEL_RESOURCE_ATTRIBUTES");
        }
        if (raw != null) {
            for (String pair : raw.split(",")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && "service.name".equals(pair.substring(0, eq).trim())) {
                    String fromResourceAttrs = pair.substring(eq + 1).trim();
                    if (isUsable(fromResourceAttrs)) {
                        return fromResourceAttrs;
                    }
                }
            }
        }
        return "dpn-federator-gateway";
    }

    /**
     * Resolves the fixed Kubernetes Deployment-name part of this pod's HOSTNAME (e.g. HOSTNAME
     * "dpn-federator-client-2-7d9f8b6c5d-xk2pq" -> "dpn-federator-client-2"), by dropping its
     * trailing two hyphen-separated segments - the ReplicaSet-hash and pod-hash Kubernetes always
     * appends to a Deployment-managed pod's generated name - so the rendered value stays the same
     * stable string across that pod's restarts/rollouts instead of changing on every one. Falls
     * back to {@code fallbackComponentName} when HOSTNAME is unset/blank/the literal "null", or
     * doesn't have at least two trailing segments to strip (e.g. local runs, tests, or a HOSTNAME
     * that isn't Kubernetes-generated).
     */
    private static String resolveContainerName(String fallbackComponentName) {
        return truncateToDeploymentName(System.getenv("HOSTNAME"), fallbackComponentName);
    }

    /**
     * Pure string logic behind {@link #resolveContainerName(String)}, split out so it's testable
     * without needing to mock/set the HOSTNAME env var. Drops {@code hostname}'s trailing two
     * hyphen-separated segments (the ReplicaSet-hash and pod-hash Kubernetes appends to a
     * Deployment-managed pod's generated name) and returns {@code fallback} when {@code hostname}
     * is unusable or doesn't have at least two trailing segments to strip.
     */
    private static String truncateToDeploymentName(String hostname, String fallback) {
        if (!isUsable(hostname)) {
            return fallback;
        }
        String[] segments = hostname.split("-");
        if (segments.length <= 2) {
            return fallback;
        }
        return String.join("-", java.util.Arrays.copyOfRange(segments, 0, segments.length - 2));
    }

    /**
     * True for a real, non-placeholder value - rejects null/blank AND the literal (case
     * insensitive) text "null", which is what a nil Helm value becomes when it is piped through
     * {@code toJson}/similar stringification into an env var or system property, rather than
     * being left genuinely unset. Without this check, resolveComponentName() would happily
     * return that literal text and stamp every log line's "component" as "null".
     */
    private static boolean isUsable(String value) {
        return value != null && !value.isBlank() && !"null".equalsIgnoreCase(value.trim());
    }

    /**
     * The component name {@link ComponentConverter} renders for logback.xml's CONSOLE appender
     * {@code %component} pattern token - see {@link #componentName}'s Javadoc for why this is a
     * plain static field rather than a Logback {@code LoggerContext} property.
     */
    static String getComponentName() {
        return componentName;
    }

    /**
     * The container name {@link ComponentConverter} renders for logback.xml's CONSOLE appender
     * {@code %component} pattern token (shown as {@code component.name=...}) - see {@link
     * #containerName}'s Javadoc for how this differs from {@link #getComponentName()}.
     */
    static String getContainerName() {
        return containerName;
    }

    public static OpenTelemetry get() {
        if (openTelemetry == null) {
            throw new IllegalStateException(
                    "OpenTelemetryConfig.initialize() must be called before OpenTelemetryConfig.get()");
        }
        return openTelemetry;
    }
}