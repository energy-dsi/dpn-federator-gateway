// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.
package uk.gov.dbt.ndtp.federator.common.telemetry;

import ch.qos.logback.classic.pattern.ClassicConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

/**
 * Logback pattern converter backing logback.xml's CONSOLE appender {@code %component} token
 * (registered there via {@code <conversionRule conversionWord="component" .../>}).
 *
 * <p>Reads {@link OpenTelemetryConfig#getContainerName()} - a plain static field - rather than
 * anything carried on the {@link ILoggingEvent} itself (a Logback {@code LoggerContext} property,
 * MDC, etc.), precisely because this logger's appender chain includes
 * {@code io.opentelemetry.instrumentation.logback.mdc.v1_0.OpenTelemetryAppender} ("OTEL_MDC"),
 * which rebuilds each event to inject trace_id/span_id and in doing so drops the event's
 * {@code LoggerContextVO} snapshot that a {@code %property{...}} converter would have depended on
 * - see {@link OpenTelemetryConfig}'s {@code componentName} field Javadoc for the full
 * investigation. A plain static field has no such per-event snapshot to go stale.
 *
 * <p>Deliberately the fixed Kubernetes Deployment name (e.g. "dpn-federator-client-2", truncated
 * from the pod's HOSTNAME), not the OTel service name ("federator-client") - see
 * {@link OpenTelemetryConfig#getContainerName()}'s Javadoc for why the two are tracked
 * separately.
 */
public final class ComponentConverter extends ClassicConverter {

    @Override
    public String convert(ILoggingEvent event) {
        return OpenTelemetryConfig.getContainerName();
    }
}
