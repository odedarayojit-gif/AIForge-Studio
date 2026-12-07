package com.aiforge.backend.controller;

import com.aiforge.backend.service.MathEngineService;
import com.aiforge.backend.util.MathEngine.MathEvaluationResult;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/math")
public class MathController {

    private final MathEngineService mathEngineService;

    public MathController(MathEngineService mathEngineService) {
        this.mathEngineService = mathEngineService;
    }

    @PostMapping("/evaluate")
    public ResponseEntity<MathEvaluationResult> evaluate(@RequestBody Map<String, String> request) {
        if (request == null) {
            return ResponseEntity.badRequest().body(
                    mathEngineService.evaluateExpression("")
            );
        }
        String expr = request.get("expression");
        if (expr != null && !expr.isBlank()) {
            MathEvaluationResult result = mathEngineService.evaluateExpression(expr);
            return result.success() ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
        }
        String query = request.get("query");
        if (query != null && !query.isBlank()) {
            MathEvaluationResult result = mathEngineService.tryEvaluateNaturalLanguage(query)
                    .orElseGet(() -> mathEngineService.evaluateExpression(query));
            return result.success() ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
        }
        return ResponseEntity.badRequest().body(mathEngineService.evaluateExpression(""));
    }
}
