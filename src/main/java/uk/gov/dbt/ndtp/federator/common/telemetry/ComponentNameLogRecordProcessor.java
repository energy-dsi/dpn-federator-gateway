// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.
package uk.gov.dbt.ndtp.federator.common.telemetry;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.logs.LogRecordProcessor;
import io.opentelemetry.sdk.logs.ReadWriteLogRecord;

/**
 * Stamps a "component.name" attribute onto every log record emitted by this JVM, so the Data
 * Prepper mapping that already produces log.component for the Python pipeline (keyed off the
 * literal "component.name" attribute) also fires for federator logs - without needing
 * .addKeyValue("component.name", ...) at every individual log call site.
 *
 * <p>Deliberately the fixed JVM-wide Kubernetes Deployment name (e.g. "dpn-federator-server-2" -
 * see {@link OpenTelemetryConfig#getContainerName()}) on every record, NOT the per-class
 * logger/instrumentation-scope name (tried once, reverted) - OpenSearch's "Component Health
 * State" dashboard panel and its log.component filter both treat component as one of a small,
 * stable set of per-instance identifiers shared with the Python pipeline's own components (e.g.
 * "consumer-file-extractor", "producer-topic-adaptor-bp-natural-gas"); stamping a different value
 * per logger class fragmented each federator instance into dozens of one-off component values, so
 * filtering the dashboard excluded almost all of that instance's actual log volume. Data Prepper
 * already exposes the per-class logger name separately as log.scope for anyone who needs that
 * granularity. Using the Deployment name (rather than the plain "federator-server"/
 * "federator-client" service name) also keeps this value consistent with what LAW's console
 * logs show as component.name, so the two systems agree on the same identifier per instance.
 */
final class ComponentNameLogRecordProcessor implements LogRecordProcessor {

    private static final AttributeKey<String> COMPONENT_NAME = AttributeKey.stringKey("component.name");

    private final String componentName;

    ComponentNameLogRecordProcessor(String componentName) {
        this.componentName = componentName;
    }

    @Override
    public void onEmit(Context context, ReadWriteLogRecord logRecord) {
        logRecord.setAttribute(COMPONENT_NAME, componentName);
    }
}
