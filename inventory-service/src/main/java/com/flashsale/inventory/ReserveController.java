package com.flashsale.inventory;

import com.flashsale.common.ApiException;
import com.flashsale.common.ValidId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ReserveController {

    record ReserveRequest(@ValidId String storeId, @ValidId String productId,
                          @NotNull @Min(1) @Max(1000) Integer qty) {
    }

    @PostMapping("/api/cart/reserve")
    void reserve(@Valid @RequestBody ReserveRequest request) {
        throw ApiException.notBuiltYet("reserving stock", 2);
    }
}
