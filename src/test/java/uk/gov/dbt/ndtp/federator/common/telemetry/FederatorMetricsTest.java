// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.common.telemetry;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;

class FederatorMetricsTest {

    @Test
    void attributesCarryOrganizationAndProduct() {
        Attributes attrs = FederatorMetrics.attributes("ndtp", "traffic-sensors");
        assertEquals("ndtp", attrs.get(AttributeKey.stringKey("organization")));
        assertEquals("traffic-sensors", attrs.get(AttributeKey.stringKey("product")));
    }

    @Test
    void missingOrBlankValuesBecomeUnknown() {
        Attributes attrs = FederatorMetrics.attributes(null, "  ");
        assertEquals("unknown", attrs.get(AttributeKey.stringKey("organization")));
        assertEquals("unknown", attrs.get(AttributeKey.stringKey("product")));
    }

    @Test
    void recordingIsANoOpWhenTelemetryIsNotInitialised() {
        Attributes attrs = FederatorMetrics.attributes("ndtp", "p");
        assertDoesNotThrow(() -> {
            FederatorMetrics.topicStreamStarted(attrs);
            FederatorMetrics.topicMessageReceived(attrs);
            FederatorMetrics.topicStreamEnded(attrs);
            FederatorMetrics.fileLoadingStarted(attrs);
            FederatorMetrics.fileTransferCompleted(attrs, FederatorMetrics.STATUS_SUCCESS, 10, 5);
            FederatorMetrics.fileTransferCompleted(attrs, FederatorMetrics.STATUS_ERROR, 0, 5);
            FederatorMetrics.fileLoadingEnded(attrs);
        });
    }
}
