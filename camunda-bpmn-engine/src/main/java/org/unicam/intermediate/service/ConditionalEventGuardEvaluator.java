package org.unicam.intermediate.service;

import lombok.extern.slf4j.Slf4j;
import org.camunda.bpm.engine.delegate.DelegateExecution;
import org.springframework.stereotype.Service;
import org.unicam.intermediate.models.pojo.Participant;
import org.unicam.intermediate.service.environmental.EnvironmentDataService;
import org.unicam.intermediate.service.participant.ParticipantDataService;
import org.unicam.intermediate.service.participant.ParticipantService;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service("conditionalEventGuardEvaluator")
@Slf4j
public class ConditionalEventGuardEvaluator {

    // Regex patterns for parsing conditional expressions
    private static final Pattern CONDITION_PATTERN = Pattern.compile(
            "^(.+?)\\.([A-Za-z0-9_-]+)\\s*(==|!=|>=|<=|>|<)\\s*(.+)$"
    );
    private static final Pattern ATTRIBUTE_REFERENCE_PATTERN = Pattern.compile(
            "^([A-Za-z_][A-Za-z0-9_ -]*)\\.([A-Za-z0-9_-]+)$"
    );
    // Regex pattern for parsing collection quantifier expressions (exist or for all)
    private static final Pattern COLLECTION_QUANTIFIER_PATTERN = Pattern.compile(
            "^(exist|for\\s+all)\\s+([A-Za-z0-9_]+)\\s+in\\s*\\(\\s*(.+?)\\s*\\)\\s+such\\s+that\\s+\\2\\.([A-Za-z0-9_-]+)\\s*(==|!=|>=|<=|>|<)\\s*(.+)$",
            Pattern.CASE_INSENSITIVE
    );

    private final EnvironmentDataService environmentDataService;
    private final ParticipantDataService participantDataService;
    private final ParticipantService participantService;
    private final ConcurrentMap<String, Boolean> previousResults = new ConcurrentHashMap<>();
    private final Set<String> reportedMissingCollections = ConcurrentHashMap.newKeySet();

    public ConditionalEventGuardEvaluator(EnvironmentDataService environmentDataService,
                                          ParticipantDataService participantDataService,
                                          ParticipantService participantService) {
        this.environmentDataService = environmentDataService;
        this.participantDataService = participantDataService;
        this.participantService = participantService;
    }

    /**
     * Evaluate a conditional event guard expression against the current state of the environment and participant.
     * @param execution the execution context of the process instance
     * @param rawExpression the raw conditional expression to evaluate
     * @return true if the condition is met, false otherwise
     */
    public boolean evaluate(DelegateExecution execution, String rawExpression) {
        if (execution == null || rawExpression == null || rawExpression.isBlank()) {
            return false;
        }

        // Retrieve the participantId from the execution
        String participantId = null;
        Object runtimeParticipant = execution.getVariable("participantId");
        if (runtimeParticipant != null) {
            participantId = String.valueOf(runtimeParticipant);
        }

        if (participantId == null || participantId.isBlank()) {
            participantId = participantService.resolveParticipantFromExecution(execution);
        }

        // Evaluate collection quantifier expressions (exist or for all)
        Boolean collectionResult = evaluateCollectionQuantifier(rawExpression, participantId, execution);
        if (collectionResult != null) {
            return evaluateOnTransition(execution, rawExpression, collectionResult);
        }

        // Resolve myPlace() using the current position of the participant
        String resolvedExpression = resolveMyPlace(
                rawExpression,
                execution.getProcessDefinitionId(),
                participantId
        );

        // If myPlace() is still present in the resolved expression, it means we are waiting for the participant's position to be available
        if (rawExpression.contains("myPlace()") && resolvedExpression.contains("myPlace()")) {
            return false;
        }

        // Evaluate the resolved expression against the current state of the environment
        boolean result = evaluateCondition(resolvedExpression, execution.getCurrentActivityId());
        return evaluateOnTransition(execution, resolvedExpression, result);
    }

    //----------------Private Helper Methods ------------//

    /**
     * Evaluate a collection quantifier expression (exist or for all) against the current state of the environment.
     * @param expression the collection quantifier expression to evaluate
     * @param participantId the ID of the participant, used to resolve myPlace() if present
     * @param execution the DelegateExecution context of the process instance
     * @return true if the collection quantifier condition is satisfied, false if not, or null if the expression is not a collection quantifier
     */
    private Boolean evaluateCollectionQuantifier(String expression, String participantId, DelegateExecution execution) {
        Matcher matcher = COLLECTION_QUANTIFIER_PATTERN.matcher(expression.trim());
        if (!matcher.matches()) {
            return null;
        }

        String activityId = execution.getCurrentActivityId();
        // Extract the collection reference and resolve it to a list of physical places
        String collectionReference = matcher.group(3).trim();
        String position = participantDataService.getParticipant(participantId)
                .map(Participant::getPosition).orElse(null);
        String quantifier = matcher.group(1).replaceAll("\\s+", " ").toLowerCase();
        String attribute = matcher.group(4);
        String operator = matcher.group(5);
        String expected = unquote(matcher.group(6).trim());
        var resolved = environmentDataService.resolvePhysicalPlaceCollection(
                collectionReference, position, execution::getVariable);
        if (resolved.isEmpty()) {
            String warningKey = activityId + "|" + expression;
            if (reportedMissingCollections.add(warningKey)) {
                log.warn("[ConditionalEventEvaluator] Cannot resolve collection for condition '{}' | activity={}",
                        expression, activityId);
            }
            return false;
        }
        // Evaluate the collection condition based on the quantifier (exist or for all)
        var places = resolved.get();
        if (places.isEmpty()) {
            return false;
        }

        boolean result = "exist".equals(quantifier)
                ? places.stream().anyMatch(place -> matches(place.getAttributes(), attribute, operator, expected))
                : places.stream().allMatch(place -> matches(place.getAttributes(), attribute, operator, expected));
        log.debug("[ConditionalEventEvaluator] Collection condition '{}' evaluated to {} | activity={}",
                expression, result, activityId);
        return result;
    }

    /**
     * Check if the attributes of a physical place match the given condition.
     * @param attributes the attributes of the physical place
     * @param attribute the attribute key to check
     * @param operator the comparison operator (==, !=, >, <, >=, <=)
     * @param expected the expected value to compare against
     * @return true if the attribute matches the condition, false otherwise
     */
    private boolean matches(java.util.Map<String, Object> attributes,
                            String attribute,
                            String operator,
                            String expected) {
        if (attributes == null || !attributes.containsKey(attribute)) {
            return false;
        }
        return compare(attributes.get(attribute), operator, expected);
    }

    private boolean evaluateOnTransition(DelegateExecution execution, String expression, boolean result) {
        String key = execution.getProcessInstanceId()
                + "|" + execution.getCurrentActivityId()
                + "|" + expression;
        Boolean previous = previousResults.put(key, result);
        return result && !Boolean.TRUE.equals(previous);
    }

    /**
     * Resolve the myPlace() function in the expression using the participant's current position.
     * @param expression the condition expression potentially containing myPlace()
     * @param processDefinitionId the ID of the process definition
     * @param participantId the ID of the participant
     * @return the expression with myPlace() replaced by the participant's position, or the original expression if myPlace() cannot be resolved
     */
    private String resolveMyPlace(String expression, String processDefinitionId, String participantId) {
        if (expression == null || !expression.contains("myPlace()")) {
            return expression;
        }

        if (participantId == null || participantId.isBlank()) {
            return expression;
        }

        Optional<Participant> participantOpt = participantDataService.getParticipant(participantId);
        if (participantOpt.isEmpty()) {
            String participantName = participantService.getParticipantName(processDefinitionId, participantId);
            if (participantName != null && !participantName.equals(participantId)) {
                participantOpt = participantDataService.getParticipantByName(participantName);
            }
        }

        return participantOpt
                .map(participant -> {
                    String position = participant.getPosition();
                    if (position == null || position.isBlank()) {
                        return expression;
                    }
                    return expression.replace("myPlace()", position);
                })
                .orElse(expression);
    }

    /**
     * Evaluate a single condition expression against the current state of the environment.
     * @param resolvedExpression the condition expression with myPlace() resolved
     * @param activityId the ID of the activity
     * @return true if the condition is satisfied, false otherwise
     */
    private boolean evaluateCondition(String resolvedExpression, String activityId) {
        try {
            String expression = resolvedExpression.trim();

            // Handle logical AND and OR operators
            if (expression.contains("&&")) {
                return Arrays.stream(expression.split("\\s*&&\\s*"))
                        .map(String::trim)
                        .filter(part -> !part.isBlank())
                        .allMatch(part -> evaluateCondition(part, activityId));
            }
            if (expression.contains("||")) {
                return Arrays.stream(expression.split("\\s*\\|\\|\\s*"))
                        .map(String::trim)
                        .filter(part -> !part.isBlank())
                        .anyMatch(part -> evaluateCondition(part, activityId));
            }

            // Match the condition pattern
            Matcher matcher = CONDITION_PATTERN.matcher(expression);
            if (!matcher.matches()) {
                return false;
            }

            // Extract components of the condition
            String placeId = matcher.group(1).trim();
            String attributeKey = matcher.group(2);
            String operator = matcher.group(3);
            String expectedOperand = matcher.group(4).trim();
            String expectedText = unquote(expectedOperand);

            // Check if the placeId is a logical place and handle count/size attributes
            Optional<String> logicalPlaceId = environmentDataService.resolveLogicalPlaceId(placeId);
            if (logicalPlaceId.isPresent()
                    && ("count".equalsIgnoreCase(attributeKey) || "size".equalsIgnoreCase(attributeKey))) {
                int actualCount = environmentDataService.countPhysicalPlacesInLogicalPlace(logicalPlaceId.get());
                log.debug("[DEBUG-CONDITIONAL] Logical place: '{}' | Attribute: '{}' | Actual Value: '{}' | Condition: '{}'",
                        placeId, attributeKey, actualCount, resolvedExpression);
                return compare(actualCount, operator, expectedText);
            }

            // Retrieve the attribute value from the environment data service
            Optional<Object> attrValueOpt = environmentDataService.getPhysicalPlaceAttribute(placeId, attributeKey);
            if (attrValueOpt.isEmpty()) {
                return false;
            }

            Object actualValue = attrValueOpt.get();
            String actualText = String.valueOf(actualValue).trim();
            log.debug("[DEBUG-CONDITIONAL] Place: '{}' | Attribute: '{}' | Actual Value: '{}' | Condition: '{}'",
                    placeId, attributeKey, actualText, resolvedExpression);

            // Check if the expected operand is a reference to another attribute (e.g., "placeId.attributeKey")
            Matcher attributeReference = ATTRIBUTE_REFERENCE_PATTERN.matcher(expectedOperand);
            if (attributeReference.matches()) {
                Optional<Object> expectedValue = environmentDataService.getPhysicalPlaceAttribute(
                        attributeReference.group(1).trim(), attributeReference.group(2));
                if (expectedValue.isEmpty()) {
                    log.warn("[ConditionalEventEvaluator] Attribute reference '{}' not found for activity '{}'",
                            expectedOperand, activityId);
                    return false;
                }
                expectedText = String.valueOf(expectedValue.get()).trim();
            }

            return compare(actualValue, operator, expectedText);
        } catch (Exception e) {
            log.warn("[ConditionalEventEvaluator] Could not evaluate '{}' for activity '{}': {}",
                    resolvedExpression, activityId, e.getMessage());
            return false;
        }
    }

    /**
     * Compare the actual value with the expected value based on the operator.
     * @param actualValue the actual value to compare
     * @param operator the comparison operator
     * @param expectedText the expected value as a string
     * @return true if the comparison is true, false otherwise
     */
    private boolean compare(Object actualValue, String operator, String expectedText) {
        if (actualValue == null) {
            return "!=".equals(operator) && !"null".equalsIgnoreCase(expectedText);
        }

        String actualText = String.valueOf(actualValue).trim();
        // Handle boolean comparisons
        if (isBoolean(actualText) && isBoolean(expectedText)) {
            boolean actual = Boolean.parseBoolean(actualText);
            boolean expected = Boolean.parseBoolean(expectedText);
            return "==".equals(operator) ? actual == expected
                    : "!=".equals(operator) && actual != expected;
        }

        try {
            double actualNumber = Double.parseDouble(actualText);
            double expectedNumber = Double.parseDouble(expectedText);
            // Handle numeric comparisons
            return switch (operator) {
                case "==" -> Double.compare(actualNumber, expectedNumber) == 0;
                case "!=" -> Double.compare(actualNumber, expectedNumber) != 0;
                case ">" -> actualNumber > expectedNumber;
                case "<" -> actualNumber < expectedNumber;
                case ">=" -> actualNumber >= expectedNumber;
                case "<=" -> actualNumber <= expectedNumber;
                default -> false;
            };
        } catch (NumberFormatException ignored) {
            int comparison = actualText.compareToIgnoreCase(expectedText);
            return switch (operator) {
                case "==" -> comparison == 0;
                case "!=" -> comparison != 0;
                default -> false;
            };
        }
    }

    private boolean isBoolean(String value) {
        return "true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value);
    }

    /**
     * Remove quotes from a string if it starts and ends with the same quote character (single or double).
     * @param value the string to unquote
     * @return the unquoted string, or the original string if it was not quoted
     */
    private String unquote(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}