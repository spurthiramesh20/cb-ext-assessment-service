package com.igot.cb.assessment.service;

import com.igot.cb.common.model.SBApiResponse;

import java.util.Map;

public interface AIAssessmentEvaluationService {

    SBApiResponse evaluateAssessmentAnswer(Map<String, Object> requestBody, String authUserToken);
}
