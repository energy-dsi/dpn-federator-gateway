// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.server.metrics;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import io.grpc.stub.ServerCallStreamObserver;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import uk.gov.dbt.ndtp.federator.common.model.dto.ProducerConfigDTO;
import uk.gov.dbt.ndtp.federator.common.model.dto.ProducerDTO;
import uk.gov.dbt.ndtp.federator.common.model.dto.ProductDTO;
import uk.gov.dbt.ndtp.federator.server.grpc.LimitedServerCallStreamObserver;
import uk.gov.dbt.ndtp.federator.server.interfaces.StreamObservable;
import uk.gov.dbt.ndtp.grpc.FileChunk;
import uk.gov.dbt.ndtp.grpc.FileStreamEvent;
import uk.gov.dbt.ndtp.grpc.KafkaByteBatch;
import uk.gov.dbt.ndtp.grpc.StreamWarning;

/** Producer-side (server) metrics: labels, topic stream counting and the file send state machine. */
class ProducerMetricsTest {

    private static final Attributes LABELS = FederatorProducerMetrics.attributes("ORG", "prod", "consumer-1");

    /** Records every call so the tests can assert exactly what would have been exported. */
    private static final class RecordingSink implements ProducerMetricsSink {
        final List<String> calls = new ArrayList<>();
        long bytes;

        @Override
        public void topicStreamStarted(Attributes a) {
            calls.add("topicStreamStarted");
        }

        @Override
        public void topicStreamEnded(Attributes a) {
            calls.add("topicStreamEnded");
        }

        @Override
        public void topicMessageSent(Attributes a) {
            calls.add("topicMessageSent");
        }

        @Override
        public void fileSendingStarted(Attributes a) {
            calls.add("fileSendingStarted");
        }

        @Override
        public void fileSendingEnded(Attributes a) {
            calls.add("fileSendingEnded");
        }

        @Override
        public void fileTransferCompleted(Attributes a, String status, long b, long durationMs) {
            calls.add("fileTransferCompleted:" + status);
            bytes = b;
        }
    }

    private static final class FakeStream<T> implements StreamObservable<T> {
        final List<T> sent = new ArrayList<>();
        boolean errored;
        boolean completed;
        boolean failOnNext;
        boolean cancelled;

        @Override
        public void onNext(T value) {
            if (failOnNext) throw new IllegalStateException("client gone");
            sent.add(value);
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setOnCancelHandler(Runnable r) {}

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void onError(Exception e) {
            errored = true;
        }

        @Override
        public void onCompleted() {
            completed = true;
        }

        @Override
        public void setOnReadyHandler(Runnable r) {}
    }

    private static FileStreamEvent chunk(long seq, int dataBytes, boolean last, long fileSize) {
        return FileStreamEvent.newBuilder()
                .setChunk(FileChunk.newBuilder()
                        .setFileName("f.nt")
                        .setFileSequenceId(seq)
                        .setIsLastChunk(last)
                        .setFileSize(fileSize)
                        .setChunkData(ByteString.copyFrom(new byte[dataBytes]))
                        .build())
                .build();
    }

    // ------------------------------------------------------------------ labels

    @Test
    void labelsComeFromTheProducerThatOwnsTheTopic() {
        ProducerConfigDTO cfg = ProducerConfigDTO.builder()
                .producers(List.of(ProducerDTO.builder()
                        .name("ENV PRODUCER-1")
                        .products(List.of(
                                ProductDTO.builder().name("Other").topic("other-topic").build(),
                                ProductDTO.builder().name("Rotary Product-1").topic("Topic-A").build()))
                        .build()))
                .build();
        Attributes a = ProducerMetricLabels.resolve(cfg, " topic-a ", "client-9");
        assertEquals("ENVPRODUCER1", a.get(AttributeKey.stringKey("organization")));
        assertEquals("Rotary Product-1", a.get(AttributeKey.stringKey("product")));
        assertEquals("client-9", a.get(AttributeKey.stringKey("consumer")));
    }

    @Test
    void consumerLabelIsTheNameWithTheClientId() {
        ProductDTO files = ProductDTO.builder().name("F").topic("file-t").build();
        files.setConsumers(List.of(
                uk.gov.dbt.ndtp.federator.common.model.dto.ConsumerDTO.builder()
                        .name(" BP Consumer ")
                        .idpClientId("id-1")
                        .build(),
                uk.gov.dbt.ndtp.federator.common.model.dto.ConsumerDTO.builder()
                        .name("")
                        .idpClientId("id-2")
                        .build()));
        // the stream product lists no consumers at all: the name must still be found on another product
        ProductDTO stream = ProductDTO.builder().name("S").topic("stream-t").build();
        ProducerConfigDTO cfg = ProducerConfigDTO.builder()
                .producers(List.of(ProducerDTO.builder().name("O").products(List.of(files, stream)).build()))
                .build();
        AttributeKey<String> key = AttributeKey.stringKey("consumer");
        assertEquals("BP Consumer (id-1)", ProducerMetricLabels.resolve(cfg, "file-t", "id-1").get(key));
        assertEquals("BP Consumer (id-1)", ProducerMetricLabels.resolve(cfg, "stream-t", "id-1").get(key));
        assertEquals("id-2", ProducerMetricLabels.resolve(cfg, "file-t", "id-2").get(key));
        assertEquals("id-3", ProducerMetricLabels.resolve(cfg, "stream-t", "id-3").get(key));
    }

    @Test
    void consumerNameIsFoundWhenSeveralProductsShareTheTopic() {
        // Mirrors dev-dpn01: two products use one topic. The first lists other consumers only; the
        // consumer under test is listed on the second. The name must still be resolved (not the raw id).
        String rouseId = "<<your specific value>>";
        ProductDTO first = ProductDTO.builder().name("stream-a").topic("shared-topic").build();
        first.setConsumers(List.of(uk.gov.dbt.ndtp.federator.common.model.dto.ConsumerDTO.builder()
                .name("THE ROUTE IFISA BOND")
                .idpClientId("client-42")
                .build()));
        ProductDTO second = ProductDTO.builder().name("stream-b").topic("shared-topic").build();
        second.setConsumers(List.of(uk.gov.dbt.ndtp.federator.common.model.dto.ConsumerDTO.builder()
                .name("THE ROUSE PARTNERSHIP LTD")
                .idpClientId(rouseId)
                .build()));
        ProducerConfigDTO cfg = ProducerConfigDTO.builder()
                .producers(List.of(ProducerDTO.builder().name("O").products(List.of(first, second)).build()))
                .build();
        AttributeKey<String> key = AttributeKey.stringKey("consumer");
        assertEquals(
                "THE ROUSE PARTNERSHIP LTD (" + rouseId + ")",
                ProducerMetricLabels.resolve(cfg, "shared-topic", rouseId).get(key));
        assertEquals(
                "THE ROUTE IFISA BOND (client-42)",
                ProducerMetricLabels.resolve(cfg, "shared-topic", "client-42").get(key));
    }

    @Test
    void unknownTopicOrMissingConfigFallsBackToUnknown() {
        Attributes a = ProducerMetricLabels.resolve(null, "t", null);
        assertEquals("unknown", a.get(AttributeKey.stringKey("organization")));
        assertEquals("unknown", a.get(AttributeKey.stringKey("product")));
        assertEquals("unknown", a.get(AttributeKey.stringKey("consumer")));
    }

    // ------------------------------------------------------------------ topic stream

    @Test
    void topicStreamCountsMessagesAndBalancesTheOpenStreamGauge() {
        RecordingSink sink = new RecordingSink();
        FakeStream<KafkaByteBatch> delegate = new FakeStream<>();
        MeteredTopicStream stream = new MeteredTopicStream(delegate, LABELS, sink);
        stream.streamStarted();
        stream.streamStarted(); // idempotent
        stream.onNext(KafkaByteBatch.getDefaultInstance());
        stream.onNext(KafkaByteBatch.getDefaultInstance());
        stream.streamEnded();
        stream.streamEnded(); // idempotent
        assertEquals(2, delegate.sent.size());
        assertEquals(
                List.of("topicStreamStarted", "topicMessageSent", "topicMessageSent", "topicStreamEnded"), sink.calls);
    }

    @Test
    void topicStreamEndedWithoutStartIsIgnoredAndFailedSendIsNotCounted() {
        RecordingSink sink = new RecordingSink();
        FakeStream<KafkaByteBatch> delegate = new FakeStream<>();
        delegate.failOnNext = true;
        MeteredTopicStream stream = new MeteredTopicStream(delegate, LABELS, sink);
        stream.streamEnded();
        try {
            stream.onNext(KafkaByteBatch.getDefaultInstance());
        } catch (IllegalStateException expected) {
            // the consumer is gone; the message was not delivered so it must not be counted
        }
        assertTrue(sink.calls.isEmpty());
    }

    // ------------------------------------------------------------------ file stream

    @Test
    void completedFileIsOneSuccessWithItsSize() {
        RecordingSink sink = new RecordingSink();
        MeteredFileStream stream = new MeteredFileStream(new FakeStream<>(), LABELS, sink);
        stream.onNext(chunk(7, 100, false, 250));
        stream.onNext(chunk(7, 150, false, 250));
        stream.onNext(chunk(7, 0, true, 250));
        assertEquals(
                List.of("fileSendingStarted", "fileSendingEnded", "fileTransferCompleted:success"), sink.calls);
        assertEquals(250, sink.bytes);
    }

    @Test
    void emptyFileStillCountsOnce() {
        RecordingSink sink = new RecordingSink();
        MeteredFileStream stream = new MeteredFileStream(new FakeStream<>(), LABELS, sink);
        stream.onNext(chunk(1, 0, true, 0));
        assertEquals(
                List.of("fileSendingStarted", "fileSendingEnded", "fileTransferCompleted:success"), sink.calls);
    }

    @Test
    void severalFilesInOneStreamCountSeparately() {
        RecordingSink sink = new RecordingSink();
        MeteredFileStream stream = new MeteredFileStream(new FakeStream<>(), LABELS, sink);
        stream.onNext(chunk(1, 10, false, 10));
        stream.onNext(chunk(1, 0, true, 10));
        stream.onNext(chunk(2, 20, false, 20));
        stream.onNext(chunk(2, 0, true, 20));
        assertEquals(2, sink.calls.stream().filter("fileTransferCompleted:success"::equals).count());
        assertEquals(2, sink.calls.stream().filter("fileSendingStarted"::equals).count());
        assertEquals(2, sink.calls.stream().filter("fileSendingEnded"::equals).count());
    }

    @Test
    void warningEventIsOneErrorWithoutStartingAFile() {
        RecordingSink sink = new RecordingSink();
        MeteredFileStream stream = new MeteredFileStream(new FakeStream<>(), LABELS, sink);
        stream.onNext(FileStreamEvent.newBuilder()
                .setWarning(StreamWarning.newBuilder().setSkippedSequenceId(5).setReason("VALIDATION").build())
                .build());
        assertEquals(List.of("fileTransferCompleted:error"), sink.calls);
    }

    @Test
    void cancelledStreamClosesInFlightFileOnce() {
        RecordingSink sink = new RecordingSink();
        FakeStream<FileStreamEvent> delegate = new FakeStream<>();
        MeteredFileStream stream = new MeteredFileStream(delegate, LABELS, sink);
        stream.onNext(chunk(4, 10, false, 100));
        delegate.cancelled = true;
        stream.isCancelled();
        stream.isCancelled();
        assertEquals(List.of("fileSendingStarted", "fileSendingEnded", "fileTransferCompleted:error"), sink.calls);
    }

    @Test
    @SuppressWarnings("unchecked")
    void grpcCancelThroughRealWrapperClosesInFlightFileOnce() {
        ServerCallStreamObserver<FileStreamEvent> grpc = Mockito.mock(ServerCallStreamObserver.class);
        Mockito.when(grpc.isReady()).thenReturn(true); // a bare mock is "not ready" and would block onNext
        ArgumentCaptor<Runnable> grpcCancel = ArgumentCaptor.forClass(Runnable.class);

        // LimitedServerCallStreamObserver registers its internal cancel handler on the gRPC observer.
        LimitedServerCallStreamObserver<FileStreamEvent> limited = new LimitedServerCallStreamObserver<>(grpc);
        Mockito.verify(grpc).setOnCancelHandler(grpcCancel.capture());

        RecordingSink sink = new RecordingSink();
        MeteredFileStream stream = new MeteredFileStream(limited, LABELS, sink);
        stream.onNext(chunk(8, 10, false, 100));
        assertEquals(List.of("fileSendingStarted"), sink.calls);

        // Before any cancel, polling does nothing.
        assertFalse(stream.isCancelled());
        assertEquals(List.of("fileSendingStarted"), sink.calls);

        // gRPC fires the cancel callback; the conductor then polls isCancelled().
        grpcCancel.getValue().run();
        assertTrue(stream.isCancelled());
        assertTrue(stream.isCancelled());

        assertEquals(List.of("fileSendingStarted", "fileSendingEnded", "fileTransferCompleted:error"), sink.calls);
    }

    @Test
    void errorMidFileEndsTheFileAsOneErrorAndIsPassedOn() {
        RecordingSink sink = new RecordingSink();
        FakeStream<FileStreamEvent> delegate = new FakeStream<>();
        MeteredFileStream stream = new MeteredFileStream(delegate, LABELS, sink);
        stream.onNext(chunk(3, 10, false, 100));
        stream.onError(new RuntimeException("boom"));
        assertEquals(List.of("fileSendingStarted", "fileSendingEnded", "fileTransferCompleted:error"), sink.calls);
        assertTrue(delegate.errored);
    }

    @Test
    void errorBeforeAnyChunkIsOneError() {
        RecordingSink sink = new RecordingSink();
        MeteredFileStream stream = new MeteredFileStream(new FakeStream<>(), LABELS, sink);
        stream.onError(new RuntimeException("file not found"));
        assertEquals(List.of("fileTransferCompleted:error"), sink.calls);
    }

    @Test
    void streamCompletedMidFileCountsTheUnfinishedFileAsAnError() {
        RecordingSink sink = new RecordingSink();
        FakeStream<FileStreamEvent> delegate = new FakeStream<>();
        MeteredFileStream stream = new MeteredFileStream(delegate, LABELS, sink);
        stream.onNext(chunk(4, 10, false, 100));
        stream.onCompleted();
        assertEquals(List.of("fileSendingStarted", "fileSendingEnded", "fileTransferCompleted:error"), sink.calls);
        assertTrue(delegate.completed);
    }

    @Test
    void normalCompletionAddsNothing() {
        RecordingSink sink = new RecordingSink();
        MeteredFileStream stream = new MeteredFileStream(new FakeStream<>(), LABELS, sink);
        stream.onNext(chunk(1, 10, false, 10));
        stream.onNext(chunk(1, 0, true, 10));
        int before = sink.calls.size();
        stream.onCompleted();
        assertEquals(before, sink.calls.size());
    }

    // ------------------------------------------------------------------ real recorder is a safe no-op without telemetry

    @Test
    void recorderIsANoOpWhenTelemetryIsNotInitialised() {
        assertDoesNotThrow(() -> {
            FederatorProducerMetrics m = FederatorProducerMetrics.INSTANCE;
            m.topicStreamStarted(LABELS);
            m.topicMessageSent(LABELS);
            m.topicStreamEnded(LABELS);
            m.fileSendingStarted(LABELS);
            m.fileTransferCompleted(LABELS, ProducerMetricsSink.STATUS_SUCCESS, 10, 5);
            m.fileTransferCompleted(LABELS, ProducerMetricsSink.STATUS_ERROR, 0, 0);
            m.fileSendingEnded(LABELS);
        });
    }
}
