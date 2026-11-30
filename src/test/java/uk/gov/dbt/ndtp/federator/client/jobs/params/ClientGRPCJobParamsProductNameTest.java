// SPDX-License-Identifier: Apache-2.0
// © Crown Copyright 2025. This work has been developed by the National Digital Twin Programme
// and is legally attributed to the Department for Business and Trade (UK) as the governing entity.

package uk.gov.dbt.ndtp.federator.client.jobs.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;
import uk.gov.dbt.ndtp.federator.client.connection.ConnectionProperties;

/** The product name must take part in equality, so a renamed product re-registers its recurring job. */
class ClientGRPCJobParamsProductNameTest {

    private static ClientGRPCJobParams params(String productName) {
        ConnectionProperties conn = new ConnectionProperties("client", "n/a", "SERVER", "localhost", 9443, true);
        ClientGRPCJobParams p = new ClientGRPCJobParams("topic-a", conn, "node1");
        p.setProductName(productName);
        return p;
    }

    @Test
    void sameProductNameIsEqual() {
        assertEquals(params("Rotary Product-1"), params("Rotary Product-1"));
        assertEquals(params("Rotary Product-1").hashCode(), params("Rotary Product-1").hashCode());
    }

    @Test
    void renamedProductIsNotEqual() {
        assertNotEquals(params("Rotary Product-1"), params("Rotary Product-1 renamed"));
    }

    @Test
    void missingProductNameStillEqualsAnotherMissingName() {
        assertEquals(params(null), params(null));
    }

    @Test
    void fileExchangeParamsAlsoSeeTheRename() {
        ConnectionProperties conn = new ConnectionProperties("client", "n/a", "SERVER", "localhost", 9443, true);
        FileExchangeProperties files = FileExchangeProperties.builder().sourcePath("s").destinationPath("d").build();
        ClientFileExchangeGRPCJobParams a = new ClientFileExchangeGRPCJobParams(files, "t", conn, "node1");
        ClientFileExchangeGRPCJobParams b = new ClientFileExchangeGRPCJobParams(files, "t", conn, "node1");
        a.setProductName("one");
        b.setProductName("two");
        assertNotEquals(a, b);
        b.setProductName("one");
        assertEquals(a, b);
    }
}
