// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.server.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.common.Attributes;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import uk.gov.dbt.ndtp.federator.server.grpc.LimitedServerCallStreamObserver;
import uk.gov.dbt.ndtp.grpc.FederatorServiceGrpc;
import uk.gov.dbt.ndtp.grpc.FileChunk;
import uk.gov.dbt.ndtp.grpc.FileStreamEvent;
import uk.gov.dbt.ndtp.grpc.FileStreamRequest;

/**
 * Review comment: a client that cancels mid-file must not leave the producer "files loading" gauge stuck.
 * Uses a real (in-process) gRPC call and the real wrapper chain, MeteredFileStream over
 * LimitedServerCallStreamObserver, driven the way FileConductor drives it: send, poll isCancelled, stop.
 */
class MeteredFileStreamGrpcCancelTest {

    private static final Attributes LABELS = FederatorProducerMetrics.attributes("ORG", "prod", "consumer-1");

    /** Thread-safe because the server handler and the test thread both read it. */
    private static final class Sink implements ProducerMetricsSink {
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public void topicStreamStarted(Attributes a) {}

        @Override
        public void topicStreamEnded(Attributes a) {}

        @Override
        public void topicMessageSent(Attributes a) {}

        @Override
        public void fileSendingStarted(Attributes a) {
            calls.add("fileSendingStarted");
        }

        @Override
        public void fileSendingEnded(Attributes a) {
            calls.add("fileSendingEnded");
        }

        @Override
        public void fileTransferCompleted(Attributes a, String status, long bytes, long durationMs) {
            calls.add("fileTransferCompleted:" + status);
        }
    }

    private static FileStreamEvent midFileChunk() {
        return FileStreamEvent.newBuilder()
                .setChunk(FileChunk.newBuilder()
                        .setFileName("big.bin")
                        .setFileSequenceId(1)
                        .setIsLastChunk(false)
                        .setFileSize(1_000_000)
                        .setChunkData(ByteString.copyFrom(new byte[1024]))
                        .build())
                .build();
    }

    @Test
    void clientCancelMidFileClosesTheInFlightFileOnceAsAnError() throws Exception {
        Sink sink = new Sink();
        CountDownLatch handlerFinished = new CountDownLatch(1);

        FederatorServiceGrpc.FederatorServiceImplBase service = new FederatorServiceGrpc.FederatorServiceImplBase() {
            @Override
            public void getFilesStream(FileStreamRequest request, StreamObserver<FileStreamEvent> responseObserver) {
                ServerCallStreamObserver<FileStreamEvent> grpc =
                        (ServerCallStreamObserver<FileStreamEvent>) responseObserver;
                MeteredFileStream stream = new MeteredFileStream(new LimitedServerCallStreamObserver<>(grpc), LABELS, sink);
                try {
                    // Same shape as FileConductor: while (!cancelled) { send next chunk }. The file never finishes.
                    for (int i = 0; i < 1000 && !stream.isCancelled(); i++) {
                        stream.onNext(midFileChunk());
                        Thread.sleep(20);
                    }
                } catch (Exception ignored) {
                    // onNext throws once the client has gone; the cancel poll above is what we are testing
                } finally {
                    handlerFinished.countDown();
                }
            }
        };

        String name = "cancel-test-" + UUID.randomUUID();
        Server server = InProcessServerBuilder.forName(name)
                .addService(service)
                .build()
                .start();
        ManagedChannel channel = InProcessChannelBuilder.forName(name).build();
        try {
            CountDownLatch firstChunkReceived = new CountDownLatch(1);
            ClientCall<FileStreamRequest, FileStreamEvent> call =
                    channel.newCall(FederatorServiceGrpc.getGetFilesStreamMethod(), CallOptions.DEFAULT);
            call.start(
                    new ClientCall.Listener<>() {
                        @Override
                        public void onMessage(FileStreamEvent message) {
                            firstChunkReceived.countDown();
                            call.request(1);
                        }
                    },
                    new Metadata());
            call.request(1);
            call.sendMessage(FileStreamRequest.getDefaultInstance());
            call.halfClose();

            assertTrue(firstChunkReceived.await(10, TimeUnit.SECONDS), "client should receive a chunk");
            // The wrapper records after the send returns, so the client can see the chunk a moment earlier.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!sink.calls.contains("fileSendingStarted") && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(List.of("fileSendingStarted"), sink.calls, "file is in flight before the cancel");

            call.cancel("client gave up", null); // the real gRPC cancel

            assertTrue(handlerFinished.await(10, TimeUnit.SECONDS), "server loop should stop after the cancel");
            assertEquals(
                    List.of("fileSendingStarted", "fileSendingEnded", "fileTransferCompleted:error"),
                    sink.calls,
                    "cancelled file must be closed once, as an error, so the loading gauge returns to 0");
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
        }
    }
}
