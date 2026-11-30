package uk.gov.dbt.ndtp.federator.client.jobs.params;

import java.util.Objects;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import uk.gov.dbt.ndtp.federator.client.connection.ConnectionProperties;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
public class ClientGRPCJobParams extends JobParams {

    private String topic;

    /** Product name from the management node; the metrics fall back to it when the data names no product. */
    private String productName;

    public ClientGRPCJobParams(String topic, ConnectionProperties config, String managementNodeId) {
        super();
        this.topic = topic;
        this.setConnectionProperties(config);
        this.setManagementNodeId(managementNodeId);
    }

    @Override
    public String getJobId() {
        return getJobName() + "-" + topic;
    }

    /**
     * Includes the product name: the scheduler re-registers a recurring job only when its params are not equal,
     * so a product renamed in the management node must make the params differ or the metrics keep the old name.
     */
    @Override
    public boolean equals(Object o) {
        return super.equals(o) && Objects.equals(productName, ((ClientGRPCJobParams) o).productName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), productName);
    }

    @Override
    public String toString() {
        return super.toString();
    }
}
