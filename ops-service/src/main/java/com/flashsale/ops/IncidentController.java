package com.flashsale.ops;

import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class IncidentController {

    private final PublicInvestigator investigator;

    IncidentController(PublicInvestigator investigator) {
        this.investigator = investigator;
    }

    @GetMapping("/api/incident-report")
    PublicReport report(@RequestParam(defaultValue = "") @Size(max = 200) String question) {
        return investigator.answer(question);
    }
}
