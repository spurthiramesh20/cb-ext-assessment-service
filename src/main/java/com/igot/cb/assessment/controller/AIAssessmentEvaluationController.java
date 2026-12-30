package com.igot.cb.assessment.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.igot.cb.common.model.SBApiResponse;

import org.springframework.web.bind.annotation.RequestBody;

import java.util.Map;

import org.springframework.http.ResponseEntity;

import com.igot.cb.assessment.service.AIAssessmentEvaluationService;


@RestController
@RequestMapping("/assessmentEvaluation")
public class AIAssessmentEvaluationController {
    private final AIAssessmentEvaluationService aiAssessmentEvaluationService;

    AIAssessmentEvaluationController(AIAssessmentEvaluationService aiAssessmentEvaluationService) {
        this.aiAssessmentEvaluationService = aiAssessmentEvaluationService;
    }

    @PostMapping("/v1/evaluate")
    public ResponseEntity<SBApiResponse> evaluateAssessmentAnswer(@RequestBody Map<String, Object> requestBody) {
        SBApiResponse response = aiAssessmentEvaluationService.evaluateAssessmentAnswer(requestBody);
        return new ResponseEntity<>(response, response.getResponseCode());
    }
}
