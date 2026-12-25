package com.flashsale.ops;

import com.flashsale.common.ValidId;
import com.flashsale.ops.Restock.Suggestions;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RestockController {

    private final Restock restock;

    RestockController(Restock restock) {
        this.restock = restock;
    }

    @GetMapping("/api/restock-suggestions")
    Suggestions suggestions(@RequestParam(name = "store_id", required = false) @Pattern(regexp = ValidId.PATTERN) String storeId,
                            @RequestParam(name = "cover_minutes", defaultValue = "60") @Min(1) @Max(1440) int coverMinutes,
                            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return restock.suggest(storeId, coverMinutes, limit);
    }
}
