// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.common.telemetry;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongUpDownCounter;
import io.opentelemetry.api.metrics.Meter;
import lombok.extern.slf4j.Slf4j;

/**
 * Business metrics for the federator gateway (topic streams, file transfers), exported over the same
 * OTLP path as logs and traces. Every metric carries {@code organization} and {@code product}
 * attributes so the DPN health-monitoring Perses dashboard ("Federator Gateway" section) can break
 * them down per organisation and product.
 *
 * <p>Instruments are created lazily on first use because {@link OpenTelemetryConfig#get()} throws
 * until {@link OpenTelemetryConfig#initialize()} has run. If telemetry is not initialised (for
 * example in unit tests) every call is a silent no-op and never affects the transfer itself.
 *
 * <p>Metric names (OTel) and their Prometheus form after the collector's remote-write:
 * <ul>
 *   <li>{@code federator_topic_streams_active} - up/down counter, topic streams currently receiving data</li>
 *   <li>{@code federator_topic_messages_total} - counter, messages received on topic streams</li>
 *   <li>{@code federator_file_transfers_total} - counter, completed file transfers ({@code status}=success|error)</li>
 *   <li>{@code federator_files_loading} - up/down counter, files currently being received</li>
 *   <li>{@code federator_file_transfer_bytes_total} - counter, bytes received for completed files</li>
 *   <li>{@code federator_file_transfer_duration_ms} - histogram, first chunk to staged file</li>
 * </ul>
 */
@Slf4j
public final class FederatorMetrics {

    static final String UNKNOWN = "unknown";

    private static final String METER_NAME = "uk.gov.dbt.ndtp.federator";
    private static final AttributeKey<String> ORGANIZATION = AttributeKey.stringKey("organization");
    private static final AttributeKey<String> PRODUCT = AttributeKey.stringKey("product");
    private static final AttributeKey<String> STATUS = AttributeKey.stringKey("status");

    public static final String STATUS_SUCCESS = "success";
    public static final String STATUS_ERROR = "error";

    private static volatile Instruments instruments;

    private FederatorMetrics() {}

    /** Builds the attribute set shared by every federator metric; null/blank values become "unknown". */
    public static Attributes attributes(String organization, String product) {
        return Attributes.of(ORGANIZATION, orUnknown(organization), PRODUCT, orUnknown(product));
    }

    public static void topicStreamStarted(Attributes attrs) {
        Instruments i = instruments();
        if (i != null) i.topicStreamsActive.add(1, attrs);
    }

    public static void topicStreamEnded(Attributes attrs) {
        Instruments i = instruments();
        if (i != null) i.topicStreamsActive.add(-1, attrs);
    }

    public static void topicMessageReceived(Attributes attrs) {
        Instruments i = instruments();
        if (i != null) i.topicMessages.add(1, attrs);
    }

    public static void fileLoadingStarted(Attributes attrs) {
        Instruments i = instruments();
        if (i != null) i.filesLoading.add(1, attrs);
    }

    public static void fileLoadingEnded(Attributes attrs) {
        Instruments i = instruments();
        if (i != null) i.filesLoading.add(-1, attrs);
    }

    /** Records a finished file transfer; bytes and duration are only recorded for successful transfers. */
    public static void fileTransferCompleted(Attributes attrs, String status, long bytes, long durationMs) {
        Instruments i = instruments();
        if (i == null) return;
        AttributesBuilder withStatus = attrs.toBuilder();
        withStatus.put(STATUS, status);
        i.fileTransfers.add(1, withStatus.build());
        if (STATUS_SUCCESS.equals(status)) {
            i.fileBytes.add(Math.max(bytes, 0), attrs);
            i.fileDuration.record(Math.max(durationMs, 0), attrs);
        }
    }

    private static String orUnknown(String value) {
        return value == null || value.isBlank() ? UNKNOWN : value.trim();
    }

    private static Instruments instruments() {
        Instruments local = instruments;
        if (local != null) {
            return local;
        }
        synchronized (FederatorMetrics.class) {
            if (instruments == null) {
                try {
                    instruments = new Instruments(OpenTelemetryConfig.get().getMeter(METER_NAME));
                } catch (RuntimeException e) {
                    // Telemetry not initialised (tests) or SDK unavailable: stay a no-op, retry next call.
                    log.trace("Federator metrics unavailable: {}", e.getMessage());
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
        final LongUpDownCounter filesLoading;
        final LongCounter fileBytes;
        final DoubleHistogram fileDuration;

        Instruments(Meter meter) {
            topicStreamsActive = meter.upDownCounterBuilder("federator_topic_streams_active")
                    .setDescription("Topic streams currently receiving data from a producer")
                    .setUnit("1")
                    .build();
            topicMessages = meter.counterBuilder("federator_topic_messages_total")
                    .setDescription("Messages received on topic streams")
                    .setUnit("1")
                    .build();
            fileTransfers = meter.counterBuilder("federator_file_transfers_total")
                    .setDescription("File transfers finished, by status")
                    .setUnit("1")
                    .build();
            filesLoading = meter.upDownCounterBuilder("federator_files_loading")
                    .setDescription("Files currently being received")
                    .setUnit("1")
                    .build();
            fileBytes = meter.counterBuilder("federator_file_transfer_bytes_total")
                    .setDescription("Bytes received for completed file transfers")
                    .setUnit("By")
                    .build();
            fileDuration = meter.histogramBuilder("federator_file_transfer_duration_ms")
                    .setDescription("Time from first chunk to staged file")
                    .setUnit("ms")
                    .build();
        }
    }
}
