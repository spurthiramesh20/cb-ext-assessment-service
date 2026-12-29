package com.igot.cb.assessment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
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
import org.springframework.core.io.DefaultResourceLoader;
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
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.igot.cb.common.util.ProjectUtil.createDefaultResponse;
import static com.igot.cb.common.util.ProjectUtil.updateErrorDetails;

@Service
public class AIAssessmentEvaluationServiceImpl implements AIAssessmentEvaluationService {

    private static final Logger logger = LoggerFactory.getLogger(AIAssessmentEvaluationServiceImpl.class);

    // Placeholders in the user prompt; SCENARIO is left empty when no scenario is given
    private static final List<String> PROMPT_PLACEHOLDERS = List.of("PARAMETERS", "QUESTION_TYPE", "SCENARIO", "QUESTION",
            "QUESTION_VALUES", "USER_VALUES", "CREATOR_RATIONALE", "LEARNER_RATIONALE");
    private static final Pattern PROMPT_PLACEHOLDER_PATTERN =
            Pattern.compile("\\{\\{(" + String.join("|", PROMPT_PLACEHOLDERS) + ")}}");
    // Prompt tags removed from user input
    private static final Pattern INPUT_TAG_PATTERN = Pattern.compile(
            "</?\\s*(parameters|question_type|scenario|question|question_values|user_values|creator_rationale|learner_rationale)\\s*>",
            Pattern.CASE_INSENSITIVE);

    private final ObjectMapper mapper;
    private final AccessTokenValidator accessTokenValidator;
    private final CbExtAssessmentServerProperties serverProperties;

    private Client geminiClient;
    private PromptTemplate promptTemplate;
    // Parameter name -> its definition and score levels
    private Map<String, String> parameterDefinitions;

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
        // The parameters file is a temporary stand-in for the database
        parameterDefinitions = loadParameters(serverProperties.getAiEvaluationParametersPath().strip());
        promptTemplate = loadPrompt(serverProperties.getAiEvaluationPromptPath().strip(), Constants.AI_PROMPT_VERSION, PROMPT_PLACEHOLDERS);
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
            // caller errors are returned as they are, Gemini errors as a generic unavailable message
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

    /** Routes the answer to its question type's evaluator and returns its evaluation as the result. */
    private Map<String, Object> evaluateByQuestionType(Map<String, Object> requestBody) {
        String questionType = readText(requestBody, Constants.AI_QUESTION_TYPE);
        if (StringUtils.isBlank(questionType)) {
            throw new EvaluationException(Constants.INVALID_INPUT, "questionType is required");
        }
        String type = questionType.strip().toLowerCase(Locale.ROOT);
        Map<String, Object> evaluation = switch (type) {
            case Constants.OPEN_TEXT, Constants.MCQ_SCA, Constants.MCQ_MCA, Constants.FTB, Constants.MTF ->
                    evaluateRationale(requestBody, type);
            default -> throw new EvaluationException(Constants.INVALID_INPUT, "Unsupported questionType: " + type);
        };
        return evaluation;
    }

    /** Reads a text field from the request body; a value that is not text is invalid input. */
    private String readText(Map<String, Object> requestBody, String key) {
        Object value = requestBody.get(key);
        if (value != null && !(value instanceof String)) {
            throw new EvaluationException(Constants.INVALID_INPUT, key + " must be text");
        }
        return (String) value;
    }

    // ---------------------------------------------------------------- rationale scoring

    /** Scores the learner's rationale against the creator's chosen parameters; the same for every question type. */
    private Map<String, Object> evaluateRationale(Map<String, Object> requestBody, String questionType) {
        String qUuid = readRequiredText(requestBody, Constants.Q_UUID);
        String scenario = readText(requestBody, Constants.SCENARIO);
        String question = readRequiredText(requestBody, Constants.QUESTION);
        // Context for mcq, ftb and mtf (required for them, not used for open-text): what the question offers and what the learner chose
        String questionValues = readContext(requestBody, Constants.QUESTION_VALUES);
        String userValues = readContext(requestBody, Constants.USER_VALUES);
        if (!Constants.OPEN_TEXT.equals(questionType)) {
            if (questionValues == null) {
                throw new EvaluationException(Constants.INVALID_INPUT, Constants.QUESTION_VALUES + " is required for " + questionType + " questions");
            }
            if (userValues == null) {
                throw new EvaluationException(Constants.INVALID_INPUT, Constants.USER_VALUES + " is required for " + questionType + " questions");
            }
        }
        String creatorRationale = readRequiredText(requestBody, Constants.CREATOR_RATIONALE);
        // A missing or blank learner rationale is allowed; the prompt scores it 0 on every parameter
        String learnerRationale = StringUtils.defaultString(readText(requestBody, Constants.LEARNER_RATIONALE)).strip();
        Map<String, Integer> weights = readEvaluationCriteria(requestBody.get(Constants.EVALUATION_CRITERIA));
        double maxScore = readMaxScore(requestBody.get(Constants.MAX_SCORE));
        GenerateContentConfig config = buildGenerationConfig(promptTemplate.system(), buildResponseSchema(weights.keySet()));
        String userPrompt = buildUserPrompt(questionType, scenario, question, questionValues, userValues,
                creatorRationale, learnerRationale, weights.keySet());
        return callGeminiWithRetry(config, userPrompt, reply -> parseResponse(reply, qUuid, weights, maxScore));
    }

    /** Reads a text field that must be present and not blank. */
    private String readRequiredText(Map<String, Object> requestBody, String key) {
        String value = readText(requestBody, key);
        if (StringUtils.isBlank(value)) {
            throw new EvaluationException(Constants.INVALID_INPUT, key + " is required");
        }
        return value.strip();
    }

    /** Reads an optional context field (text, list or object) as text; null when it is missing or empty. */
    private String readContext(Map<String, Object> requestBody, String key) {
        Object value = requestBody.get(key);
        if (value == null || (value instanceof String text && text.isBlank())
                || (value instanceof Collection<?> items && items.isEmpty())
                || (value instanceof Map<?, ?> entries && entries.isEmpty())) {
            return null;
        }
        if (value instanceof String text) {
            return text.strip();
        }
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new EvaluationException(Constants.INVALID_INPUT, key + " must be text, a list or an object");
        }
    }

    /** Reads the creator's parameters and weights, in the creator's order; the weights must add up to 100. */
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
            if (!(name instanceof String parameterName) || !parameterDefinitions.containsKey(parameterName)) {
                throw new EvaluationException(Constants.INVALID_INPUT, "Unknown parameter name: " + name + ". Allowed: " + parameterDefinitions.keySet());
            }
            if (weights.containsKey(parameterName)) {
                throw new EvaluationException(Constants.INVALID_INPUT, "Parameter " + parameterName + " is listed more than once");
            }
            if (!(criterion.get(Constants.WEIGHT) instanceof Integer weight) || weight <= 0) {
                throw new EvaluationException(Constants.INVALID_INPUT, "Weight of " + parameterName + " must be a whole number greater than 0");
            }
            weights.put(parameterName, weight);
            totalWeight += weight;
        }
        if (totalWeight != Constants.AI_TOTAL_WEIGHT) {
            throw new EvaluationException(Constants.INVALID_INPUT, "Parameter weights must add up to " + Constants.AI_TOTAL_WEIGHT + ", not " + totalWeight);
        }
        return weights;
    }

    /** Reads the question's maxScore; it must be a number greater than 0. */
    private double readMaxScore(Object value) {
        if (!(value instanceof Number maxScore) || !(maxScore.doubleValue() > 0) || Double.isInfinite(maxScore.doubleValue())) {
            throw new EvaluationException(Constants.INVALID_INPUT, Constants.MAX_SCORE + " is required and must be a number greater than 0");
        }
        return maxScore.doubleValue();
    }

    /** Fills the user prompt with the chosen parameters (never their weights) and the question data; the scenario and the question and user values are added only when given. */
    private String buildUserPrompt(String questionType, String scenario, String question, String questionValues,
                                   String userValues, String creatorRationale, String learnerRationale,
                                   Collection<String> parameters) {
        String parametersText = parameters.stream().map(parameterDefinitions::get).collect(Collectors.joining("\n\n"));
        Map<String, String> values = Map.of(
                "PARAMETERS", parametersText,
                "QUESTION_TYPE", questionType,
                "SCENARIO", optionalBlock("scenario", scenario),
                "QUESTION", removeInputTags(question),
                "QUESTION_VALUES", optionalBlock("question_values", questionValues),
                "USER_VALUES", userValues == null ? "" : removeInputTags(userValues),
                "CREATOR_RATIONALE", removeInputTags(creatorRationale),
                "LEARNER_RATIONALE", removeInputTags(learnerRationale));
        return PROMPT_PLACEHOLDER_PATTERN.matcher(promptTemplate.user())
                .replaceAll(match -> Matcher.quoteReplacement(values.get(match.group(1)))).strip();
    }

    /** The text in its own prompt block, or empty when there is none. */
    private String optionalBlock(String tag, String text) {
        return StringUtils.isBlank(text) ? "" : "<" + tag + ">\n" + removeInputTags(text.strip()) + "\n</" + tag + ">\n";
    }

    /** Removes prompt tags so an input cannot break out of its block. */
    private String removeInputTags(String text) {
        return INPUT_TAG_PATTERN.matcher(text).replaceAll("[removed-tag]");
    }

    /** Checks Gemini's reply for the chosen parameters (extra keys are ignored) and builds the evaluation. */
    private Map<String, Object> parseResponse(String responseText, String qUuid, Map<String, Integer> weights, double maxScore) {
        JsonNode root = readJsonObject(responseText);
        Map<String, Integer> parameterScores = new LinkedHashMap<>();
        double llmOverallScore = 0;
        for (Map.Entry<String, Integer> weight : weights.entrySet()) {
            int score = readScore(weight.getKey(), root.path(weight.getKey()));
            // LLM overall score (0-5) is the sum of score x weight, with the weights as fractions of 100
            llmOverallScore += (double) score * weight.getValue() / Constants.AI_TOTAL_WEIGHT;
            parameterScores.put(weight.getKey(), score);
        }
        return buildEvaluation(qUuid, llmOverallScore, maxScore, parameterScores,
                root.path(Constants.AI_AREAS_OF_IMPROVEMENT).asText("").strip(), root.path(Constants.AI_AREAS_DOING_WELL).asText("").strip());
    }

    /** Builds the evaluation; the answer score is scaled from the unrounded LLM overall score (0-5) to the question's maxScore, and rounded only here. */
    private Map<String, Object> buildEvaluation(String qUuid, double llmOverallScore, double maxScore,
                                                Map<String, Integer> parameterScores,
                                                String areasOfImprovement, String areasDoingWell) {
        Map<String, Object> evaluation = new LinkedHashMap<>();
        evaluation.put(Constants.AI_OUTPUT_Q_UUID, qUuid);
        evaluation.putAll(parameterScores);
        evaluation.put(Constants.AI_AREAS_OF_IMPROVEMENT, areasOfImprovement);
        evaluation.put(Constants.AI_AREAS_DOING_WELL, areasDoingWell);
        evaluation.put(Constants.AI_LLM_PARAMETER_SCORE, round(llmOverallScore));
        evaluation.put(Constants.AI_OVERALL_LLM_SCORE, round(llmOverallScore * maxScore / Constants.AI_LLM_MAX_SCORE));
        return evaluation;
    }

    /** Reads one score; it must be a whole number from 0 to 5. */
    private int readScore(String parameter, JsonNode scoreNode) {
        if (!scoreNode.isIntegralNumber()) {
            throw invalidLlmOutput(parameter + " score is missing or not a whole number");
        }
        int score = scoreNode.asInt();
        if (score < Constants.AI_LLM_MIN_SCORE || score > Constants.AI_LLM_MAX_SCORE) {
            throw invalidLlmOutput(parameter + " score " + score + " is outside " + Constants.AI_LLM_MIN_SCORE + "-" + Constants.AI_LLM_MAX_SCORE);
        }
        return score;
    }

    /** JSON format Gemini must reply in: a score for each chosen parameter, then the two texts. */
    private Schema buildResponseSchema(Collection<String> parameters) {
        Schema stringSchema = Schema.builder().type(Type.Known.STRING).build();
        Map<String, Schema> properties = new LinkedHashMap<>();
        parameters.forEach(parameter -> properties.put(parameter, Schema.builder().type(Type.Known.INTEGER).build()));
        properties.put(Constants.AI_AREAS_OF_IMPROVEMENT, stringSchema);
        properties.put(Constants.AI_AREAS_DOING_WELL, stringSchema);
        List<String> fields = new ArrayList<>(properties.keySet());

        return Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(properties)
                .required(fields)
                .propertyOrdering(fields)
                .build();
    }

    // ---------------------------------------------------------------- LLM plumbing, shared by every question type

    /** Calls Gemini and parses the reply; retries temporary failures with a doubling wait, up to gemini.max.attempts. */
    private Map<String, Object> callGeminiWithRetry(GenerateContentConfig config, String prompt,
                                                    Function<String, Map<String, Object>> parser) {
        int maxAttempts = Math.max(1, serverProperties.getGeminiMaxAttempts());
        EvaluationException lastFailure = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt > 1) {
                waitBeforeRetry(serverProperties.getGeminiRetryBackoffMs() << (attempt - 2));
            }
            try {
                return parser.apply(callGemini(config, prompt));
            } catch (EvaluationException e) {
                logger.warn("Gemini attempt {}/{} failed. errorType: {}, message: {}",
                        attempt, maxAttempts, e.errorType, e.getMessage());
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
            throw invalidLlmOutput("response is not valid JSON");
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
                .credentials(credentials.createScoped(List.of(Constants.AI_CLOUD_PLATFORM_SCOPE)))
                .httpOptions(HttpOptions.builder().timeout(serverProperties.getGeminiTimeoutMs()).build())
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

    /** Reads one version's system and user prompts from a prompt .yml file; fails startup if any is missing. */
    @SuppressWarnings("unchecked")
    private PromptTemplate loadPrompt(String path, String version, List<String> requiredPlaceholders) {
        Map<String, Object> file = readYaml(path, "prompt file");
        if (file == null || !(file.get("versions") instanceof Map<?, ?> versions)
                || !(versions.get(version) instanceof Map<?, ?> versionYaml)) {
            throw new IllegalStateException(path + " must define versions." + version);
        }
        Map<String, Object> yaml = (Map<String, Object>) versionYaml;
        String source = path + " versions." + version;
        String systemPrompt = readPromptText(yaml, "system_prompt", source);
        String userPrompt = readPromptText(yaml, "user_prompt", source);
        for (String placeholder : requiredPlaceholders) {
            if (!userPrompt.contains("{{" + placeholder + "}}")) {
                throw new IllegalStateException(source + " is missing the placeholder {{" + placeholder + "}}");
            }
        }
        return new PromptTemplate(version, systemPrompt, userPrompt);
    }

    /** Reads the parameter names and their definitions from a .yml file; fails startup if none or one is blank. */
    private Map<String, String> loadParameters(String path) {
        Map<String, Object> file = readYaml(path, "parameters file");
        if (file == null || !(file.get("parameters") instanceof Map<?, ?> section) || section.isEmpty()) {
            throw new IllegalStateException(path + " must define parameters");
        }
        Map<String, String> definitions = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : section.entrySet()) {
            if (!(entry.getKey() instanceof String name) || !(entry.getValue() instanceof String definition) || definition.isBlank()) {
                throw new IllegalStateException(path + " must define a non-blank text for each parameter, check " + entry.getKey());
            }
            definitions.put(name, definition.strip());
        }
        return definitions;
    }

    /** Reads a .yml file; a plain path is read from the classpath, file: reads a file outside the jar. */
    private Map<String, Object> readYaml(String path, String description) {
        try (InputStream inputStream = new DefaultResourceLoader().getResource(path).getInputStream()) {
            return new Yaml().load(inputStream);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Could not read " + description + " " + path, e);
        }
    }

    /** Reads one non-blank prompt from the parsed .yml file. */
    private String readPromptText(Map<String, Object> yaml, String key, String path) {
        Object text = yaml.get(key);
        if (!(text instanceof String promptText) || promptText.isBlank()) {
            throw new IllegalStateException(path + " must define a non-blank " + key);
        }
        return promptText.strip();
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

    /** One prompt file: its version and the system and user prompt templates. */
    private record PromptTemplate(String version, String system, String user) {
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
