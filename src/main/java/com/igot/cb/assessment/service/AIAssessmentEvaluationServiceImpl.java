package com.igot.cb.assessment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.genai.Client;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponsePromptFeedback;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import com.igot.cb.common.model.SBApiResponse;
import com.igot.cb.common.util.AccessTokenValidator;
import com.igot.cb.common.util.CbExtAssessmentServerProperties;
import com.igot.cb.common.util.Constants;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.igot.cb.common.util.ProjectUtil.createDefaultResponse;
import static com.igot.cb.common.util.ProjectUtil.updateErrorDetails;

@Service
public class AIAssessmentEvaluationServiceImpl implements AIAssessmentEvaluationService {

    private static final Logger logger = LoggerFactory.getLogger(AIAssessmentEvaluationServiceImpl.class);

    // Gemini call settings
    private static final int GEMINI_TIMEOUT_MS = 60_000;
    private static final List<String> CLOUD_PLATFORM_SCOPE = List.of("https://www.googleapis.com/auth/cloud-platform");
    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_BACKOFF_MS = 1_000;

    // Open-text prompt and rubric scale (each criterion's definition is in the prompt file)
    private static final String OPEN_TEXT_PROMPT_PATH = "prompts/open_text.yml";
    // Version under `versions:` in the prompt file that this code uses
    private static final String OPEN_TEXT_PROMPT_VERSION = "v1";
    private static final int MIN_SCORE = 0;
    private static final int MAX_SCORE = 5;
    // Criteria the assessment creator can choose from; the weights of the chosen ones must add up to TOTAL_WEIGHT
    private static final List<String> OPEN_TEXT_CRITERIA = List.of("accuracy_and_correctness", "answer_relevance",
            "completeness", "reasoning_and_application", "communication_and_clarity", "depth_and_specificity");
    private static final int TOTAL_WEIGHT = 100;
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };
    // Placeholders in the system prompt: the chosen criteria's blocks, and their lines in the example output JSON
    private static final String RUBRIC_PLACEHOLDER = "{{RUBRIC}}";
    private static final String OUTPUT_CRITERIA_PLACEHOLDER = "{{OUTPUT_CRITERIA}}";
    // Placeholders in the user prompt
    private static final List<String> OPEN_TEXT_PLACEHOLDERS = List.of("QUESTION", "EXPECTED_ANSWER", "LEARNER_ANSWER");
    private static final Pattern OPEN_TEXT_PLACEHOLDER_PATTERN =
            Pattern.compile("\\{\\{(" + String.join("|", OPEN_TEXT_PLACEHOLDERS) + ")}}");
    // Prompt tags removed from user input
    private static final Pattern OPEN_TEXT_INPUT_TAG_PATTERN =
            Pattern.compile("</?\\s*(question|expected_answer|learner_answer)\\s*>", Pattern.CASE_INSENSITIVE);

    private final ObjectMapper mapper;
    private final AccessTokenValidator accessTokenValidator;
    private final CbExtAssessmentServerProperties serverProperties;

    private Client geminiClient;
    private PromptTemplate openTextPrompt;

    public AIAssessmentEvaluationServiceImpl(ObjectMapper mapper, AccessTokenValidator accessTokenValidator,
                                             CbExtAssessmentServerProperties serverProperties) {
        this.mapper = mapper;
        this.accessTokenValidator = accessTokenValidator;
        this.serverProperties = serverProperties;
    }

    /** Prepares the Gemini client and loads the prompts once at startup. */
    @PostConstruct
    void init() {
        geminiClient = createGeminiClient();
        openTextPrompt = loadPrompt(OPEN_TEXT_PROMPT_PATH, OPEN_TEXT_PROMPT_VERSION, OPEN_TEXT_PLACEHOLDERS, OPEN_TEXT_CRITERIA);
    }

    /** Closes the Gemini client on shutdown. */
    @PreDestroy
    void closeGeminiClient() {
        if (geminiClient != null) {
            geminiClient.close();
        }
    }

    /** Checks the token, evaluates the answer and wraps the result or the error in the response. */
    @Override
    public SBApiResponse evaluateAssessmentAnswer(Map<String, Object> requestBody, String authUserToken) {
        SBApiResponse response = createDefaultResponse(Constants.API_AI_ASSESSMENT_EVALUATE);
        try {
            validateAuthToken(authUserToken);
            response.setResult(evaluateByQuestionType(requestBody));
        } catch (EvaluationException e) {
            logger.warn("AI evaluation failed. questionType: {}, errorType: {}, message: {}",
                    requestBody.get(Constants.AI_QUESTION_TYPE), e.errorType, e.getMessage());
            // 400 for caller errors, 502 for Gemini errors
            boolean clientError = Constants.AI_UNAUTHORIZED.equals(e.errorType) || Constants.INVALID_INPUT.equals(e.errorType);
            HttpStatus status = clientError ? HttpStatus.BAD_REQUEST : HttpStatus.BAD_GATEWAY;
            String message = clientError ? e.getMessage() : "AI evaluation service is unavailable";
            setError(response, e.errorType, message, status);
        } catch (Exception e) {
            logger.error("AI evaluation failed unexpectedly. questionType: {}", requestBody.get(Constants.AI_QUESTION_TYPE), e);
            setError(response, Constants.UNEXPECTED_ERROR, "AI evaluation failed", HttpStatus.INTERNAL_SERVER_ERROR);
        }
        return response;
    }

    /** Rejects the request when the token does not belong to a user. */
    private void validateAuthToken(String authUserToken) {
        if (StringUtils.isBlank(accessTokenValidator.fetchUserIdFromAccessToken(authUserToken))) {
            throw new EvaluationException(Constants.AI_UNAUTHORIZED, Constants.USER_ID_DOESNT_EXIST);
        }
    }

    /** Routes the answer to its question type's evaluator and builds the result. */
    private Map<String, Object> evaluateByQuestionType(Map<String, Object> requestBody) {
        String questionType = readText(requestBody, Constants.AI_QUESTION_TYPE);
        if (StringUtils.isBlank(questionType)) {
            throw new EvaluationException(Constants.INVALID_INPUT, "questionType is required");
        }
        String type = questionType.strip().toLowerCase(Locale.ROOT);
        Map<String, Object> evaluation = switch (type) {
            case Constants.OPEN_TEXT -> evaluateOpenText(requestBody);
            default -> throw new EvaluationException(Constants.INVALID_INPUT, "Unsupported questionType: " + type);
        };
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(Constants.AI_QUESTION_TYPE, type);
        result.put("evaluated", evaluation != null);
        if (evaluation != null) {
            result.put("evaluation", evaluation);
        }
        return result;
    }

    /** Reads a text field from the request body; a value that is not text is invalid input. */
    private String readText(Map<String, Object> requestBody, String key) {
        Object value = requestBody.get(key);
        if (value != null && !(value instanceof String)) {
            throw new EvaluationException(Constants.INVALID_INPUT, key + " must be text");
        }
        return (String) value;
    }

    // ---------------------------------------------------------------- open-text

    /** Evaluates an open-text answer; returns null for a blank answer, which is not evaluated. */
    private Map<String, Object> evaluateOpenText(Map<String, Object> requestBody) {
        String question = readText(requestBody, Constants.QUESTION);
        String expectedAnswer = readText(requestBody, Constants.EXPECTED_ANSWER);
        String userAnswer = readText(requestBody, Constants.USER_ANSWER);
        if (StringUtils.isAnyBlank(question, expectedAnswer)) {
            throw new EvaluationException(Constants.INVALID_INPUT, "question and expectedAnswer are required");
        }
        // Validated before the blank-answer check, so a bad setup is caught even when the answer is empty
        Map<String, Integer> weights = readEvaluationCriteria(requestBody.get(Constants.EVALUATION_CRITERIA));
        Number maxMarks = readMaxMarks(requestBody.get(Constants.MAX_MARKS));
        if (StringUtils.isBlank(userAnswer)) {
            return null;
        }
        GenerateContentConfig config = buildGenerationConfig(buildOpenTextSystemPrompt(weights.keySet()),
                buildOpenTextResponseSchema(weights.keySet()));
        String prompt = buildOpenTextPrompt(question, expectedAnswer, userAnswer.strip());
        return callGeminiWithRetry(config, prompt, reply -> parseOpenTextResponse(reply, weights, maxMarks));
    }

    /** Reads the creator's criteria and weights, in the creator's order; the weights must add up to 100. */
    private Map<String, Integer> readEvaluationCriteria(Object value) {
        if (!(value instanceof List<?> items) || items.isEmpty()) {
            throw new EvaluationException(Constants.INVALID_INPUT, Constants.EVALUATION_CRITERIA + " must be a non-empty list");
        }
        Map<String, Integer> weights = new LinkedHashMap<>();
        long totalWeight = 0;
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> criterion)) {
                throw new EvaluationException(Constants.INVALID_INPUT, "Each " + Constants.EVALUATION_CRITERIA + " item must have a name and a weight");
            }
            Object name = criterion.get(Constants.NAME);
            if (!(name instanceof String criterionName) || !OPEN_TEXT_CRITERIA.contains(criterionName)) {
                throw new EvaluationException(Constants.INVALID_INPUT, "Unknown criterion name: " + name + ". Allowed: " + OPEN_TEXT_CRITERIA);
            }
            if (weights.containsKey(criterionName)) {
                throw new EvaluationException(Constants.INVALID_INPUT, "Criterion " + criterionName + " is listed more than once");
            }
            if (!(criterion.get(Constants.WEIGHT) instanceof Integer weight) || weight <= 0) {
                throw new EvaluationException(Constants.INVALID_INPUT, "Weight of " + criterionName + " must be a whole number greater than 0");
            }
            weights.put(criterionName, weight);
            totalWeight += weight;
        }
        if (totalWeight != TOTAL_WEIGHT) {
            throw new EvaluationException(Constants.INVALID_INPUT, "Criterion weights must add up to " + TOTAL_WEIGHT + ", not " + totalWeight);
        }
        return weights;
    }

    /** Reads the optional maxMarks; when present it must be a number greater than 0. */
    private Number readMaxMarks(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number maxMarks) || !(maxMarks.doubleValue() > 0) || Double.isInfinite(maxMarks.doubleValue())) {
            throw new EvaluationException(Constants.INVALID_INPUT, Constants.MAX_MARKS + " must be a number greater than 0");
        }
        return maxMarks;
    }

    /** System prompt with only the chosen criteria's blocks and example JSON lines, in the creator's order; never any weights. */
    private String buildOpenTextSystemPrompt(Collection<String> criteria) {
        List<String> blocks = criteria.stream().map(openTextPrompt.criteria()::get).toList();
        List<String> outputLines = criteria.stream()
                .map(criterion -> "  \"" + criterion + "\": {\"rationale\": \"<one sentence>\", \"score\": <0-5>},")
                .toList();
        return openTextPrompt.system()
                .replace(RUBRIC_PLACEHOLDER, String.join("\n\n", blocks))
                .replace(OUTPUT_CRITERIA_PLACEHOLDER, String.join("\n", outputLines));
    }

    /** Fills the user prompt, removing input tags so an answer cannot break out of its block. */
    private String buildOpenTextPrompt(String question, String expectedAnswer, String userAnswer) {
        Map<String, String> values = Map.of(
                "QUESTION", question,
                "EXPECTED_ANSWER", expectedAnswer,
                "LEARNER_ANSWER", userAnswer);
        return OPEN_TEXT_PLACEHOLDER_PATTERN.matcher(openTextPrompt.user()).replaceAll(match -> Matcher.quoteReplacement(
                OPEN_TEXT_INPUT_TAG_PATTERN.matcher(values.get(match.group(1))).replaceAll("[removed-tag]")));
    }

    /** Checks Gemini's reply for the chosen criteria (extra keys are ignored) and builds the evaluation. */
    private Map<String, Object> parseOpenTextResponse(String responseText, Map<String, Integer> weights, Number maxMarks) {
        JsonNode root = readJsonObject(responseText);
        Map<String, Object> criteria = new LinkedHashMap<>();
        double overallPercentage = 0;
        for (Map.Entry<String, Integer> weight : weights.entrySet()) {
            JsonNode criterionNode = root.path(weight.getKey());
            int score = readScore(weight.getKey(), criterionNode.get("score"));
            // Each criterion adds (score / 5) of its weight; the weights add up to 100
            overallPercentage += (double) score * weight.getValue() / MAX_SCORE;
            Map<String, Object> criterion = new LinkedHashMap<>();
            criterion.put(Constants.WEIGHT, weight.getValue());
            criterion.put("score", score);
            criterion.put("rationale", criterionNode.path("rationale").asText("").strip());
            criteria.put(weight.getKey(), criterion);
        }
        return buildOpenTextEvaluation(overallPercentage, maxMarks, criteria, root.path("feedback").asText().strip(),
                mapper.convertValue(root.path("areasDoneWell"), STRING_LIST),
                mapper.convertValue(root.path("areasToImprove"), STRING_LIST));
    }

    /** Builds the evaluation; marks are worked out from the unrounded percentage, and both are rounded only here. */
    private Map<String, Object> buildOpenTextEvaluation(double overallPercentage, Number maxMarks,
                                                        Map<String, Object> criteria, String feedback,
                                                        List<String> areasDoneWell, List<String> areasToImprove) {
        Map<String, Object> evaluation = new LinkedHashMap<>();
        evaluation.put("overallPercentage", round(overallPercentage));
        if (maxMarks != null) {
            evaluation.put("marksAwarded", round(overallPercentage / 100 * maxMarks.doubleValue()));
            evaluation.put(Constants.MAX_MARKS, maxMarks.doubleValue());
        }
        evaluation.put("criteria", criteria);
        evaluation.put("feedback", feedback);
        evaluation.put("areasDoneWell", areasDoneWell);
        evaluation.put("areasToImprove", areasToImprove);
        evaluation.put("promptVersion", openTextPrompt.version());
        evaluation.put("model", serverProperties.getGeminiModel());
        return evaluation;
    }

    /** Reads one score; it must be a whole number from 0 to 5. */
    private int readScore(String parameter, JsonNode scoreNode) {
        if (scoreNode == null || !scoreNode.isIntegralNumber()) {
            throw invalidLlmOutput(parameter + " score is missing or not a whole number");
        }
        int score = scoreNode.asInt();
        if (score < MIN_SCORE || score > MAX_SCORE) {
            throw invalidLlmOutput(parameter + " score " + score + " is outside " + MIN_SCORE + "-" + MAX_SCORE);
        }
        return score;
    }

    /** JSON format Gemini must reply in: the chosen criteria, then feedback and the two lists. */
    private Schema buildOpenTextResponseSchema(Collection<String> criteria) {
        Schema stringSchema = Schema.builder().type(Type.Known.STRING).build();
        Schema stringListSchema = Schema.builder().type(Type.Known.ARRAY).items(stringSchema).build();
        Schema parameterSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(Map.of("rationale", stringSchema, "score", Schema.builder().type(Type.Known.INTEGER).build()))
                .required(List.of("rationale", "score"))
                .propertyOrdering(List.of("rationale", "score"))
                .build();

        Map<String, Schema> properties = new LinkedHashMap<>();
        criteria.forEach(parameter -> properties.put(parameter, parameterSchema));
        properties.put("feedback", stringSchema);
        properties.put("areasDoneWell", stringListSchema);
        properties.put("areasToImprove", stringListSchema);
        List<String> fields = new ArrayList<>(properties.keySet());

        return Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(properties)
                .required(fields)
                .propertyOrdering(fields)
                .build();
    }

    // ---------------------------------------------------------------- LLM plumbing, shared by every question type

    /** Calls Gemini and parses the reply; retries temporary failures with a doubling wait, up to MAX_ATTEMPTS. */
    private Map<String, Object> callGeminiWithRetry(GenerateContentConfig config, String prompt,
                                                    Function<String, Map<String, Object>> parser) {
        EvaluationException lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (attempt > 1) {
                waitBeforeRetry(RETRY_BACKOFF_MS << (attempt - 2));
            }
            try {
                return parser.apply(callGemini(config, prompt));
            } catch (EvaluationException e) {
                logger.warn("Gemini attempt {}/{} failed. errorType: {}, message: {}",
                        attempt, MAX_ATTEMPTS, e.errorType, e.getMessage());
                if (!e.retryable) {
                    throw e;
                }
                lastFailure = e;
            }
        }
        throw lastFailure;
    }

    /** Makes one Gemini call; 429, 5xx and network errors are marked as retryable. */
    private String callGemini(GenerateContentConfig config, String prompt) {
        if (geminiClient == null) {
            throw new EvaluationException(Constants.LLM_NOT_CONFIGURED, "gemini.credential.path is not configured");
        }
        try {
            return extractResponseText(geminiClient.models.generateContent(serverProperties.getGeminiModel(), prompt, config));
        } catch (ApiException e) {
            boolean retryable = e.code() == 429 || e.code() >= 500;
            throw new EvaluationException(Constants.LLM_ERROR, "Gemini returned HTTP " + e.code() + ": " + e.message(), retryable);
        } catch (GenAiIOException e) {
            throw new EvaluationException(Constants.LLM_ERROR, "Could not reach Gemini: " + e.getMessage(), true);
        }
    }

    /** Returns the reply text. A blocked prompt or a reply stopped early (safety, length) is not retried. */
    private String extractResponseText(GenerateContentResponse response) {
        FinishReason stopReason = response.finishReason();
        if (stopReason != null && stopReason.knownEnum() != FinishReason.Known.STOP) {
            throw new EvaluationException(Constants.LLM_ERROR, "Gemini stopped early: " + stopReason);
        }
        String text = response.text();
        if (StringUtils.isNotBlank(text)) {
            return text;
        }
        String blockReason = response.promptFeedback()
                .flatMap(GenerateContentResponsePromptFeedback::blockReason)
                .map(Object::toString)
                .orElse(null);
        if (blockReason != null) {
            throw new EvaluationException(Constants.LLM_ERROR, "Gemini blocked the prompt: " + blockReason);
        }
        throw new EvaluationException(Constants.LLM_ERROR, "Gemini returned no text", true);
    }

    /** Waits before the next attempt. */
    private void waitBeforeRetry(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EvaluationException(Constants.LLM_ERROR, "Interrupted while waiting to retry");
        }
    }

    /** Parses the reply as a JSON object. */
    private JsonNode readJsonObject(String responseText) {
        JsonNode root;
        try {
            root = mapper.readTree(responseText);
        } catch (JsonProcessingException e) {
            throw invalidLlmOutput("response is not valid JSON: " + e.getOriginalMessage());
        }
        if (!root.isObject()) {
            throw invalidLlmOutput("response is not a JSON object");
        }
        return root;
    }

    /** Creates the Vertex AI client from the service-account file; null if not configured. */
    private Client createGeminiClient() {
        if (StringUtils.isBlank(serverProperties.getGeminiCredentialPath())) {
            logger.warn("gemini.credential.path is not configured. AI evaluation requests will fail with {}.", Constants.LLM_NOT_CONFIGURED);
            return null;
        }
        ServiceAccountCredentials credentials;
        try (InputStream inputStream = new FileInputStream(serverProperties.getGeminiCredentialPath().strip())) {
            credentials = ServiceAccountCredentials.fromStream(inputStream);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the Gemini credentials file " + serverProperties.getGeminiCredentialPath(), e);
        }
        return Client.builder()
                .vertexAI(serverProperties.isGeminiVertexAi())
                .project(serverProperties.getGeminiProjectId())
                .location(serverProperties.getGeminiLocation())
                .credentials(credentials.createScoped(CLOUD_PLATFORM_SCOPE))
                .httpOptions(HttpOptions.builder().timeout(GEMINI_TIMEOUT_MS).build())
                .build();
    }

    /** System prompt, JSON output in the given schema, and temperature 0 for consistent scoring. */
    private GenerateContentConfig buildGenerationConfig(String systemPrompt, Schema responseSchema) {
        return GenerateContentConfig.builder()
                .systemInstruction(Content.fromParts(Part.fromText(systemPrompt)))
                .temperature(0f)
                .responseMimeType("application/json")
                .responseSchema(responseSchema)
                .build();
    }

    /** Reads one version's prompts and criteria blocks from a prompt .yml file; fails startup if any is missing. */
    @SuppressWarnings("unchecked")
    private PromptTemplate loadPrompt(String path, String version, List<String> requiredPlaceholders,
                                      List<String> requiredCriteria) {
        Map<String, Object> file;
        try (InputStream inputStream = new ClassPathResource(path).getInputStream()) {
            file = new Yaml().load(inputStream);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Could not read prompt file " + path, e);
        }
        if (file == null || !(file.get("versions") instanceof Map<?, ?> versions)
                || !(versions.get(version) instanceof Map<?, ?> versionYaml)) {
            throw new IllegalStateException(path + " must define versions." + version);
        }
        Map<String, Object> yaml = (Map<String, Object>) versionYaml;
        String source = path + " versions." + version;
        String systemPrompt = readPromptText(yaml, "system_prompt", source);
        String userPrompt = readPromptText(yaml, "user_prompt", source);
        for (String placeholder : List.of(RUBRIC_PLACEHOLDER, OUTPUT_CRITERIA_PLACEHOLDER)) {
            if (!systemPrompt.contains(placeholder)) {
                throw new IllegalStateException(source + " system_prompt is missing the placeholder " + placeholder);
            }
        }
        for (String placeholder : requiredPlaceholders) {
            if (!userPrompt.contains("{{" + placeholder + "}}")) {
                throw new IllegalStateException(source + " is missing the placeholder {{" + placeholder + "}}");
            }
        }
        Object criteriaSection = yaml.get("criteria");
        Map<?, ?> criteriaYaml = criteriaSection instanceof Map<?, ?> section ? section : Map.of();
        Map<String, String> criteria = new LinkedHashMap<>();
        for (String criterion : requiredCriteria) {
            if (!(criteriaYaml.get(criterion) instanceof String block) || block.isBlank()) {
                throw new IllegalStateException(source + " must define a non-blank criteria block for " + criterion);
            }
            criteria.put(criterion, block.strip());
        }
        return new PromptTemplate(version, systemPrompt, userPrompt, criteria);
    }

    /** Reads one non-blank prompt from the parsed .yml file. */
    private String readPromptText(Map<String, Object> yaml, String key, String path) {
        Object text = yaml.get(key);
        if (!(text instanceof String prompt) || prompt.isBlank()) {
            throw new IllegalStateException(path + " must define a non-blank " + key);
        }
        return prompt.strip();
    }

    /** Puts the error type, message and HTTP status on the response. */
    private void setError(SBApiResponse response, String errorType, String message, HttpStatus status) {
        response.getParams().setErr(errorType);
        updateErrorDetails(response, message, status);
    }

    /** A bad reply from Gemini; retryable, since another attempt may produce a valid one. */
    private EvaluationException invalidLlmOutput(String detail) {
        return new EvaluationException(Constants.INVALID_LLM_OUTPUT, "Invalid LLM output: " + detail, true);
    }

    /** Rounds to 2 decimal places. */
    private double round(double value) {
        return Math.round(value * 100) / 100.0;
    }

    /** One prompt file: its version, the system prompt template, the user prompt template and the criteria blocks. */
    private record PromptTemplate(String version, String system, String user, Map<String, String> criteria) {
    }

    /** An evaluation failure with its error type and whether retrying may help. */
    private static class EvaluationException extends RuntimeException {
        private final String errorType;
        private final boolean retryable;

        EvaluationException(String errorType, String message) {
            this(errorType, message, false);
        }

        EvaluationException(String errorType, String message, boolean retryable) {
            super(message);
            this.errorType = errorType;
            this.retryable = retryable;
        }
    }
}
