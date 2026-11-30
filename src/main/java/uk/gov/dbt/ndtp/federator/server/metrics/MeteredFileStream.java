// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.server.metrics;

import io.opentelemetry.api.common.Attributes;
import uk.gov.dbt.ndtp.federator.server.interfaces.StreamObservable;
import uk.gov.dbt.ndtp.grpc.FileChunk;
import uk.gov.dbt.ndtp.grpc.FileStreamEvent;

/**
 * Wraps the outgoing file stream and counts what the server sends, without touching the code that reads
 * and chunks the files. A file starts with its first chunk and ends with its last chunk (success); a
 * warning event (a file event that was skipped), an error, or a stream that completes in the middle of a
 * file counts as one error. Everything is delegated unchanged.
 */
public final class MeteredFileStream implements StreamObservable<FileStreamEvent> {

    private final StreamObservable<FileStreamEvent> delegate;
    private final Attributes attributes;
    private final ProducerMetricsSink sink;

    private boolean inFlight;
    private long currentSequenceId = -1;
    private long startNanos;
    private long bytesSent;

    public MeteredFileStream(StreamObservable<FileStreamEvent> delegate, Attributes attributes) {
        this(delegate, attributes, FederatorProducerMetrics.INSTANCE);
    }

    public MeteredFileStream(StreamObservable<FileStreamEvent> delegate, Attributes attributes, ProducerMetricsSink sink) {
        this.delegate = delegate;
        this.attributes = attributes;
        this.sink = sink;
    }

    @Override
    public void onNext(FileStreamEvent event) {
        try {
            delegate.onNext(event);
        } catch (RuntimeException e) {
            // The send failed (client cancelled or gone, stalled stream). The conductor stops on this
            // exception without telling us, so close the in-flight file here or the loading gauge sticks.
            abortInFlight();
            throw e;
        }
        record(event);
    }

    private synchronized void record(FileStreamEvent event) {
        switch (event.getEventCase()) {
            case CHUNK -> recordChunk(event.getChunk());
            case WARNING -> sink.fileTransferCompleted(attributes, ProducerMetricsSink.STATUS_ERROR, 0, 0);
            default -> {
                // no payload: nothing to count
            }
        }
    }

    private void recordChunk(FileChunk chunk) {
        if (!inFlight || chunk.getFileSequenceId() != currentSequenceId) {
            failUnfinishedFile();
            inFlight = true;
            currentSequenceId = chunk.getFileSequenceId();
            startNanos = System.nanoTime();
            bytesSent = 0;
            sink.fileSendingStarted(attributes);
        }
        bytesSent += chunk.getChunkData().size();
        if (chunk.getIsLastChunk()) {
            long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
            long bytes = chunk.getFileSize() > 0 ? chunk.getFileSize() : bytesSent;
            inFlight = false;
            sink.fileSendingEnded(attributes);
            sink.fileTransferCompleted(attributes, ProducerMetricsSink.STATUS_SUCCESS, bytes, durationMs);
        }
    }

    /** A new file began while the previous one never sent its last chunk: count the earlier one as failed. */
    private void failUnfinishedFile() {
        if (inFlight) {
            inFlight = false;
            sink.fileSendingEnded(attributes);
            sink.fileTransferCompleted(attributes, ProducerMetricsSink.STATUS_ERROR, 0, 0);
        }
    }

    private synchronized void recordFailure() {
        if (inFlight) {
            failUnfinishedFile();
        } else {
            sink.fileTransferCompleted(attributes, ProducerMetricsSink.STATUS_ERROR, 0, 0);
        }
    }

    private synchronized void recordCompletion() {
        failUnfinishedFile();
    }

    /**
     * Closes a file that was still in flight as an error. Called when the stream ends without
     * onError/onCompleted reaching this wrapper (client cancel, conductor failure), so the loading gauge
     * cannot stay stuck. Safe to call repeatedly.
     */
    public synchronized void abortInFlight() {
        failUnfinishedFile();
    }

    @Override
    public void onError(Exception e) {
        recordFailure();
        delegate.onError(e);
    }

    @Override
    public void onCompleted() {
        recordCompletion();
        delegate.onCompleted();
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
        boolean cancelled = delegate.isCancelled();
        if (cancelled) {
            // A client cancel never reaches onError/onCompleted. The conductor polls this and stops, so
            // close any in-flight file now; otherwise the loading gauge stays stuck.
            abortInFlight();
        }
        return cancelled;
    }

    @Override
    public void setOnReadyHandler(Runnable onReadyHandler) {
        delegate.setOnReadyHandler(onReadyHandler);
    }
}
