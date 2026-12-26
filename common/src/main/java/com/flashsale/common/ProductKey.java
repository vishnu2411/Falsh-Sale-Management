package com.flashsale.common;

/** One product at one store: the unit that stock is counted, locked and ordered by. */
public record ProductKey(String storeId, String productId) {

    /**
     * The Kafka key of every event and command about the product, so that all of them stay in order. IDs cannot
     * contain a colon, so two products never share a key.
     */
    public String eventKey() {
        return storeId + ":" + productId;
    }
}
