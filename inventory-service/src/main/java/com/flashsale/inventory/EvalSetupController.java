package com.flashsale.inventory;

import com.flashsale.common.ProductKey;
import com.flashsale.common.UserTokens;
import com.flashsale.common.ValidId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The hook the automated tests call first. The endpoint does not exist unless the flag is on. */
@RestController
@ConditionalOnBooleanProperty("flashsale.eval.enabled")
class EvalSetupController {

    // Boxed numbers, so that a missing field is an error instead of a silent zero.
    record SetupRequest(@ValidId String storeId, @ValidId String productId,
                        @NotNull @Min(0) @Max(10_000_000) Integer stock,
                        @NotNull @Min(0) @Max(50_000) Integer users) {
    }

    record User(String id, String token) {
    }

    record SetupResponse(List<User> users) {
    }

    private final StockSeeder seeder;
    private final UserTokens tokens;

    EvalSetupController(StockSeeder seeder, UserTokens tokens) {
        this.seeder = seeder;
        this.tokens = tokens;
    }

    @PostMapping("/api/eval/setup")
    SetupResponse setup(@Valid @RequestBody SetupRequest request) {
        seeder.seed(new ProductKey(request.storeId(), request.productId()), request.stock());
        // Users are not stored. The signed token itself proves who they are.
        var users = IntStream.range(0, request.users())
                .mapToObj(n -> "user-" + UUID.randomUUID())
                .map(id -> new User(id, tokens.issue(id)))
                .toList();
        return new SetupResponse(users);
    }
}
