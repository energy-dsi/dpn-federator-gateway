// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.server.metrics;

import io.opentelemetry.api.common.Attributes;

/**
 * Where the producer side (federator server) reports what it sends to consumers. The production
 * implementation is {@link FederatorProducerMetrics}; tests supply a recording implementation.
 */
public interface ProducerMetricsSink {

    String STATUS_SUCCESS = "success";
    String STATUS_ERROR = "error";

    void topicStreamStarted(Attributes attributes);

    void topicStreamEnded(Attributes attributes);

    void topicMessageSent(Attributes attributes);

    void fileSendingStarted(Attributes attributes);

    void fileSendingEnded(Attributes attributes);

    /** Records a finished file send; bytes and duration are only meaningful for {@link #STATUS_SUCCESS}. */
    void fileTransferCompleted(Attributes attributes, String status, long bytes, long durationMs);
}
