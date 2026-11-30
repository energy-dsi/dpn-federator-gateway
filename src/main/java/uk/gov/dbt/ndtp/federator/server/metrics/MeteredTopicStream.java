// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.server.metrics;

import io.opentelemetry.api.common.Attributes;
import java.util.concurrent.atomic.AtomicBoolean;
import uk.gov.dbt.ndtp.federator.server.interfaces.StreamObservable;
import uk.gov.dbt.ndtp.grpc.KafkaByteBatch;

/**
 * Wraps the outgoing topic stream and counts what the server sends: one message per batch that was
 * actually handed to the consumer, plus the open-stream gauge. Everything else is delegated unchanged.
 */
public final class MeteredTopicStream implements StreamObservable<KafkaByteBatch> {

    private final StreamObservable<KafkaByteBatch> delegate;
    private final Attributes attributes;
    private final ProducerMetricsSink sink;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean ended = new AtomicBoolean(false);

    public MeteredTopicStream(StreamObservable<KafkaByteBatch> delegate, Attributes attributes) {
        this(delegate, attributes, FederatorProducerMetrics.INSTANCE);
    }

    public MeteredTopicStream(StreamObservable<KafkaByteBatch> delegate, Attributes attributes, ProducerMetricsSink sink) {
        this.delegate = delegate;
        this.attributes = attributes;
        this.sink = sink;
    }

    /** Marks the stream as open; safe to call more than once. */
    public void streamStarted() {
        if (started.compareAndSet(false, true)) {
            sink.topicStreamStarted(attributes);
        }
    }

    /** Marks the stream as closed; only has an effect after {@link #streamStarted()}, and only once. */
    public void streamEnded() {
        if (started.get() && ended.compareAndSet(false, true)) {
            sink.topicStreamEnded(attributes);
        }
    }

    @Override
    public void onNext(KafkaByteBatch value) {
        delegate.onNext(value);
        sink.topicMessageSent(attributes);
    }

    @Override
    public boolean isReady() {
        return delegate.isReady();
    }

    @Override
    public void setOnCancelHandler(Runnable onCancelHandler) {
        delegate.setOnCancelHandler(onCancelHandler);
    }

    @Override
    public boolean isCancelled() {
        return delegate.isCancelled();
    }

    @Override
    public void onError(Exception e) {
        delegate.onError(e);
    }

    @Override
    public void onCompleted() {
        delegate.onCompleted();
    }

    @Override
    public void setOnReadyHandler(Runnable onReadyHandler) {
        delegate.setOnReadyHandler(onReadyHandler);
    }
}
