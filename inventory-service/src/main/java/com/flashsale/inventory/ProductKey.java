package com.flashsale.inventory;

/** One product at one store: the unit that stock is counted, locked and ordered by. */
record ProductKey(String storeId, String productId) {

    /** The Kafka key. IDs cannot contain a colon, so two products never share one. */
    String eventKey() {
        return storeId + ":" + productId;
    }
}
