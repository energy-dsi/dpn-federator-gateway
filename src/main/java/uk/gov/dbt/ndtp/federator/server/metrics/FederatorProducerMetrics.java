// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.server.metrics;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongUpDownCounter;
import io.opentelemetry.api.metrics.Meter;
import lombok.extern.slf4j.Slf4j;
import uk.gov.dbt.ndtp.federator.common.telemetry.OpenTelemetryConfig;

/**
 * Producer-side (federator server) business metrics: what the gateway sends to consumers. They are
 * the counterpart of {@code FederatorMetrics}, which records what the federator client receives.
 * Every metric carries {@code organization} (producer), {@code product} and {@code consumer} (the
 * receiving client) so the dashboard can break results down per feed and per receiver.
 *
 * <p>Instruments are created lazily because {@link OpenTelemetryConfig#get()} throws until the SDK
 * is initialised. If telemetry is not available every call is a silent no-op, so sending data is
 * never affected by metrics.
 *
 * <ul>
 *   <li>{@code federator_producer_topic_streams_active} - up/down counter, topic streams currently open</li>
 *   <li>{@code federator_producer_topic_messages_total} - counter, topic messages sent</li>
 *   <li>{@code federator_producer_file_transfers_total} - counter, file sends finished ({@code status}=success|error)</li>
 *   <li>{@code federator_producer_files_loading} - up/down counter, files currently being sent</li>
 *   <li>{@code federator_producer_file_transfer_bytes_total} - counter, bytes of files sent successfully</li>
 *   <li>{@code federator_producer_file_transfer_duration_ms} - histogram, first chunk to last chunk sent</li>
 * </ul>
 */
@Slf4j
public final class FederatorProducerMetrics implements ProducerMetricsSink {

    public static final FederatorProducerMetrics INSTANCE = new FederatorProducerMetrics();

    static final String UNKNOWN = "unknown";

    private static final String METER_NAME = "uk.gov.dbt.ndtp.federator.server";
    private static final AttributeKey<String> ORGANIZATION = AttributeKey.stringKey("organization");
    private static final AttributeKey<String> PRODUCT = AttributeKey.stringKey("product");
    private static final AttributeKey<String> CONSUMER = AttributeKey.stringKey("consumer");
    private static final AttributeKey<String> STATUS = AttributeKey.stringKey("status");

    private volatile Instruments instruments;

    private FederatorProducerMetrics() {}

    /** Builds the label set shared by every producer metric; null or blank values become "unknown". */
    public static Attributes attributes(String organization, String product, String consumer) {
        return Attributes.of(
                ORGANIZATION, orUnknown(organization),
                PRODUCT, orUnknown(product),
                CONSUMER, orUnknown(consumer));
    }

    @Override
    public void topicStreamStarted(Attributes attributes) {
        Instruments i = instruments();
        if (i != null) i.topicStreamsActive.add(1, attributes);
    }

    @Override
    public void topicStreamEnded(Attributes attributes) {
        Instruments i = instruments();
        if (i != null) i.topicStreamsActive.add(-1, attributes);
    }

    @Override
    public void topicMessageSent(Attributes attributes) {
        Instruments i = instruments();
        if (i != null) i.topicMessages.add(1, attributes);
    }

    @Override
    public void fileSendingStarted(Attributes attributes) {
        Instruments i = instruments();
        if (i != null) i.filesSending.add(1, attributes);
    }

    @Override
    public void fileSendingEnded(Attributes attributes) {
        Instruments i = instruments();
        if (i != null) i.filesSending.add(-1, attributes);
    }

    @Override
    public void fileTransferCompleted(Attributes attributes, String status, long bytes, long durationMs) {
        Instruments i = instruments();
        if (i == null) return;
        AttributesBuilder withStatus = attributes.toBuilder();
        withStatus.put(STATUS, status);
        i.fileTransfers.add(1, withStatus.build());
        if (STATUS_SUCCESS.equals(status)) {
            i.fileBytes.add(Math.max(bytes, 0), attributes);
            i.fileDuration.record(Math.max(durationMs, 0), attributes);
        }
    }

    private static String orUnknown(String value) {
        return value == null || value.isBlank() ? UNKNOWN : value.trim();
    }

    private Instruments instruments() {
        Instruments local = instruments;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (instruments == null) {
                try {
                    instruments = new Instruments(OpenTelemetryConfig.get().getMeter(METER_NAME));
                } catch (RuntimeException e) {
                    // Telemetry not initialised (tests) or SDK unavailable: stay a no-op, retry next call.
                    log.trace("Producer metrics unavailable: {}", e.getMessage());
                    return null;
                }
            }
            return instruments;
        }
    }

    private static final class Instruments {
        final LongUpDownCounter topicStreamsActive;
        final LongCounter topicMessages;
        final LongCounter fileTransfers;
        final LongUpDownCounter filesSending;
        final LongCounter fileBytes;
        final DoubleHistogram fileDuration;

        Instruments(Meter meter) {
            topicStreamsActive = meter.upDownCounterBuilder("federator_producer_topic_streams_active")
                    .setDescription("Topic streams currently open to a consumer")
                    .setUnit("1")
                    .build();
            topicMessages = meter.counterBuilder("federator_producer_topic_messages_total")
                    .setDescription("Topic messages sent to consumers")
                    .setUnit("1")
                    .build();
            fileTransfers = meter.counterBuilder("federator_producer_file_transfers_total")
                    .setDescription("File sends finished, by status")
                    .setUnit("1")
                    .build();
            filesSending = meter.upDownCounterBuilder("federator_producer_files_loading")
                    .setDescription("Files currently being sent to a consumer")
                    .setUnit("1")
                    .build();
            fileBytes = meter.counterBuilder("federator_producer_file_transfer_bytes_total")
                    .setDescription("Bytes of files sent successfully")
                    .setUnit("By")
                    .build();
            fileDuration = meter.histogramBuilder("federator_producer_file_transfer_duration_ms")
                    .setDescription("Time from first chunk to last chunk sent")
                    .setUnit("ms")
                    .build();
        }
    }
}
