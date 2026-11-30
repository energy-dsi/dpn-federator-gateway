// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.server.metrics;

import io.opentelemetry.api.common.Attributes;
import java.util.List;
import uk.gov.dbt.ndtp.federator.common.model.dto.ConsumerDTO;
import uk.gov.dbt.ndtp.federator.common.model.dto.ProducerConfigDTO;
import uk.gov.dbt.ndtp.federator.common.model.dto.ProducerDTO;
import uk.gov.dbt.ndtp.federator.common.model.dto.ProductDTO;

/**
 * Works out the metric labels for a stream request from the producer configuration the server already
 * holds: the producer that owns the topic (organization), the product registered for the topic, and the
 * consumer that asked. The producer name is cleaned the same way the client cleans it, so the producer and
 * consumer sections of the dashboard show the same organization name.
 */
public final class ProducerMetricLabels {

    private static final String NON_ALPHANUMERIC = "[^a-zA-Z0-9]";

    private ProducerMetricLabels() {}

    public static Attributes resolve(ProducerConfigDTO config, String topic, String consumerId) {
        String organization = null;
        String product = null;
        ProductDTO owner = null;
        String wanted = topic == null ? null : topic.trim();
        if (config != null && config.getProducers() != null && wanted != null) {
            for (ProducerDTO producer : config.getProducers()) {
                if (producer == null || producer.getProducts() == null) continue;
                for (ProductDTO candidate : producer.getProducts()) {
                    if (candidate != null && candidate.getTopic() != null && candidate.getTopic().trim().equalsIgnoreCase(wanted)) {
                        organization = clean(producer.getName());
                        product = candidate.getName();
                        owner = candidate;
                        break;
                    }
                }
                if (product != null) break;
            }
        }
        return FederatorProducerMetrics.attributes(organization, product, consumerLabel(config, owner, consumerId));
    }

    /**
     * The consumer label: the configured name followed by the client id, e.g. {@code ACME (e32db09c-...)}, so a
     * receiver can be read by name and still be traced to its client id. The name is taken from the product that
     * owns the topic, otherwise from any product that lists the same client id (a consumer is authorised across
     * all products). With no name configured the label is the client id alone.
     */
    static String consumerLabel(ProducerConfigDTO config, ProductDTO owner, String consumerId) {
        if (consumerId == null || consumerId.isBlank()) return consumerId;
        String name = nameIn(owner, consumerId);
        if (name == null && config != null && config.getProducers() != null) {
            for (ProducerDTO producer : config.getProducers()) {
                if (producer == null || producer.getProducts() == null) continue;
                for (ProductDTO p : producer.getProducts()) {
                    name = nameIn(p, consumerId);
                    if (name != null) break;
                }
                if (name != null) break;
            }
        }
        return name == null ? consumerId : name + " (" + consumerId + ")";
    }

    private static String nameIn(ProductDTO product, String consumerId) {
        if (product == null || product.getConsumers() == null) return null;
        for (ConsumerDTO c : product.getConsumers()) {
            if (c != null && consumerId.equals(c.getIdpClientId()) && c.getName() != null && !c.getName().isBlank()) {
                return c.getName().trim();
            }
        }
        return null;
    }

    private static String clean(String name) {
        if (name == null) return null;
        String cleaned = name.replaceAll(NON_ALPHANUMERIC, "");
        return cleaned.isEmpty() ? null : cleaned;
    }
}
