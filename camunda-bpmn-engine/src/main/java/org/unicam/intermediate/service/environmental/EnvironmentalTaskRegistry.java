package org.unicam.intermediate.service.environmental;

import lombok.extern.slf4j.Slf4j;
import org.camunda.bpm.engine.OptimisticLockingException;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.RepositoryService;
import org.camunda.bpm.engine.runtime.Execution;
import org.camunda.bpm.engine.runtime.ProcessInstance;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.camunda.bpm.model.bpmn.instance.FlowElement;
import org.camunda.bpm.model.bpmn.instance.IntermediateCatchEvent;
import org.camunda.bpm.model.bpmn.instance.SequenceFlow;
import org.camunda.bpm.model.bpmn.instance.TimerEventDefinition;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.unicam.intermediate.models.dto.TourResponse;
import org.unicam.intermediate.models.dto.websocket.GpsResponse;
import org.unicam.intermediate.models.pojo.PhysicalPlace;
import org.unicam.intermediate.models.record.EnvironmentalTaskInfo;
import org.unicam.intermediate.service.ProcessVariableService;
import org.unicam.intermediate.service.EnvironmentChangeNotifier;
import org.unicam.intermediate.service.participant.ParticipantDataService;
import org.unicam.intermediate.service.participant.ParticipantService;
import org.unicam.intermediate.service.participant.UserParticipantMappingService;
import org.unicam.intermediate.service.websocket.WebSocketSessionManager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Slf4j
public class EnvironmentalTaskRegistry {

    private static final Pattern GUARD_PATTERN = Pattern.compile(
            "^(.+?)\\.([A-Za-z0-9_-]+)\\s*(==|!=|>=|<=|>|<)\\s*(.+)$"
    );
    private static final Pattern FOR_ALL_ZONE_ASSIGNMENT_PATTERN = Pattern.compile(
            "^for\\s+all\\s+([A-Za-z0-9_]+)\\s+in\\s*\\(\\s*myPlace\\(\\)\\.zone\\s*\\)\\s*,?\\s*then\\s+\\1\\.([A-Za-z0-9_-]+)\\s*=\\s*([^;]+)(?:;\\s*(.+))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern FOR_ALL_LOGICAL_PLACE_ASSIGNMENT_PATTERN = Pattern.compile(
            "^for\\s+all\\s+([A-Za-z0-9_]+)\\s+in\\s*\\(\\s*(.+?)\\s*\\)\\s*,?\\s*then\\s+\\1\\.([A-Za-z0-9_-]+)\\s*=\\s*([^;]+)(?:;\\s*(.+))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern LOGICAL_PLACE_ITEM_ACTION_PATTERN = Pattern.compile(
            "^(.+?)\\[0\\]\\.([A-Za-z0-9_-]+)\\s*=\\s*(.+)$",
            Pattern.CASE_INSENSITIVE
    );

    private static final String BPMN_ERROR_CODE_VAR = "__spaceBpmnErrorCode";
    private static final String BPMN_ERROR_MESSAGE_VAR = "__spaceBpmnErrorMessage";
    private static final String FAILED_ACTION_ERROR_CODE = "failedAction";

    private final EnvironmentDataService environmentDataService;
    private final RuntimeService runtimeService;
    private final RepositoryService repositoryService;
    private final ParticipantDataService participantDataService;
    private final ParticipantService participantService;
    private final UserParticipantMappingService userParticipantMappingService;
    private final ProcessVariableService processVariableService;
    private final EnvironmentChangeNotifier environmentChangeNotifier;
    private final ParticipantTourService participantTourService;
    private final WebSocketSessionManager webSocketSessionManager;

    private final ExpressionParser spelParser = new SpelExpressionParser();

    // executionId -> active environmental task waiting for guard=true
    private final Map<String, EnvironmentalTaskInfo> activeEnvironmentalTasks = new ConcurrentHashMap<>();
    // executionId -> epoch millis when action timer started
    private final Map<String, Long> actionTimerStartByExecutionId = new ConcurrentHashMap<>();
    // executionId:action -> notification already sent (dedup)
    private final Map<String, Boolean> sentActionNotifications = new ConcurrentHashMap<>();

    public EnvironmentalTaskRegistry(EnvironmentDataService environmentDataService,
                                     RuntimeService runtimeService,
                                     RepositoryService repositoryService,
                                     ParticipantDataService participantDataService,
                                     ParticipantService participantService,
                                     UserParticipantMappingService userParticipantMappingService,
                                     ProcessVariableService processVariableService,
                                     EnvironmentChangeNotifier environmentChangeNotifier,
                                     ParticipantTourService participantTourService,
                                     WebSocketSessionManager webSocketSessionManager) {
        this.environmentDataService = environmentDataService;
        this.runtimeService = runtimeService;
        this.repositoryService = repositoryService;
        this.participantDataService = participantDataService;
        this.participantService = participantService;
        this.userParticipantMappingService = userParticipantMappingService;
        this.processVariableService = processVariableService;
        this.environmentChangeNotifier = environmentChangeNotifier;
        this.participantTourService = participantTourService;
        this.webSocketSessionManager = webSocketSessionManager;
    }

    public void registerTask(String executionId, String activityId, String guardExpression, String action, String participantId, Double timer) {
        if (executionId == null || activityId == null) {
            log.warn("[EnvironmentalRegistry] Cannot register task with null execution/activity id");
            return;
        }

        String normalizedGuard = guardExpression != null ? guardExpression.trim() : "";
        String normalizedAction = action != null ? action.trim() : "";
        EnvironmentalTaskInfo info = new EnvironmentalTaskInfo(executionId, activityId, normalizedGuard, normalizedAction, participantId, timer);
        activeEnvironmentalTasks.put(executionId, info);

        log.info("[EnvironmentalRegistry] Registered environmental task | activity={} | execution={} | guard='{}' | action='{}' | participantId={} | timer={}",
                activityId,
                executionId,
                normalizedGuard.isEmpty() ? "(empty)" : normalizedGuard,
                normalizedAction.isEmpty() ? "(empty)" : normalizedAction,
                participantId != null ? participantId : "(empty)",
                timer != null ? timer : "(empty)");
    }

    public void removeTask(String executionId) {
        if (executionId == null) {
            return;
        }

        EnvironmentalTaskInfo removed = activeEnvironmentalTasks.remove(executionId);
        actionTimerStartByExecutionId.remove(executionId);
        clearNotificationMarkersForExecution(executionId);
        if (removed != null) {
            log.info("[EnvironmentalRegistry] Removed environmental task | activity={} | execution={}",
                    removed.activityId(), removed.executionId());
        }
    }

    public void removeTask(String executionId, String expectedActivityId) {
        if (executionId == null || expectedActivityId == null) {
            return;
        }

        EnvironmentalTaskInfo currentTask = activeEnvironmentalTasks.get(executionId);
        if (currentTask == null || !Objects.equals(currentTask.activityId(), expectedActivityId)) {
            return;
        }

        if (activeEnvironmentalTasks.remove(executionId, currentTask)) {
            actionTimerStartByExecutionId.remove(executionId);
            clearNotificationMarkersForExecution(executionId);
            log.info("[EnvironmentalRegistry] Removed environmental task | activity={} | execution={}",
                    currentTask.activityId(), currentTask.executionId());
        }
    }

    public List<Map<String, String>> getPendingActionsForParticipant(String participantId) {
        if (participantId == null || participantId.isBlank()) {
            return List.of();
        }

        List<Map<String, String>> pendingActions = new ArrayList<>();

        for (EnvironmentalTaskInfo taskInfo : activeEnvironmentalTasks.values()) {
            if (!participantId.equals(taskInfo.participantId())) {
                continue;
            }

            String action = taskInfo.action();
            if ((action == null || action.isBlank())
                    && (taskInfo.guardExpression() == null || taskInfo.guardExpression().isBlank())) {
                continue;
            }

            boolean guardSatisfied = evaluateGuard(taskInfo.guardExpression(), taskInfo.activityId(),
                    taskInfo.participantId(), taskInfo.executionId());

            Map<String, String> actionView = new LinkedHashMap<>();
            actionView.put("executionId", taskInfo.executionId());
            actionView.put("activityId", taskInfo.activityId());
            actionView.put("action", action);
            actionView.put("message", resolveTaskName(taskInfo));
            actionView.put("type", "environmental");
            String status = guardSatisfied
                    ? (actionTimerStartByExecutionId.containsKey(taskInfo.executionId())
                    ? "TIMER_WAITING" : "READY")
                    : "WAITING";
            actionView.put("status", status);
            if (taskInfo.timer() != null) {
                actionView.put("timer", String.valueOf(taskInfo.timer()));
            }
            pendingActions.add(actionView);
        }

        return pendingActions;
    }

    public List<Map<String, String>> getPendingTimerActionsForParticipant(String participantId) {
        if (participantId == null || participantId.isBlank()) {
            return List.of();
        }

        List<Map<String, String>> pendingTimers = new ArrayList<>();
        List<ProcessInstance> processInstances = runtimeService.createProcessInstanceQuery()
                .variableValueEquals("participantId", participantId)
                .active()
                .list();

        for (ProcessInstance processInstance : processInstances) {
            BpmnModelInstance model = repositoryService.getBpmnModelInstance(processInstance.getProcessDefinitionId());
            for (String activityId : runtimeService.getActiveActivityIds(processInstance.getId())) {
                FlowElement element = model.getModelElementById(activityId);
                if (!(element instanceof IntermediateCatchEvent timerEvent)
                        || timerEvent.getEventDefinitions().stream()
                        .noneMatch(TimerEventDefinition.class::isInstance)) {
                    continue;
                }

                String previousTaskName = timerEvent.getIncoming().stream()
                        .map(SequenceFlow::getSource)
                        .filter(Objects::nonNull)
                        .map(FlowElement::getName)
                        .filter(name -> name != null && !name.isBlank())
                        .findFirst()
                        .orElse(activityId);

                Map<String, String> timerView = new LinkedHashMap<>();
                timerView.put("executionId", processInstance.getId());
                timerView.put("activityId", activityId);
                timerView.put("action", "environmental");
                timerView.put("message", previousTaskName);
                timerView.put("type", "environmental");
                pendingTimers.add(timerView);
            }
        }

        return pendingTimers;
    }

    private String resolveTaskName(EnvironmentalTaskInfo taskInfo) {
        try {
            Execution execution = runtimeService.createExecutionQuery()
                    .executionId(taskInfo.executionId())
                    .singleResult();
            ProcessInstance processInstance = execution == null ? null
                    : runtimeService.createProcessInstanceQuery()
                    .processInstanceId(execution.getProcessInstanceId())
                    .singleResult();
            if (processInstance != null && processInstance.getProcessDefinitionId() != null) {
                BpmnModelInstance model = repositoryService.getBpmnModelInstance(processInstance.getProcessDefinitionId());
                FlowElement element = model.getModelElementById(taskInfo.activityId());
                if (element != null && element.getName() != null && !element.getName().isBlank()) {
                    return element.getName();
                }
            }
        } catch (Exception e) {
            log.debug("[EnvironmentalRegistry] Could not resolve task name for activity {}: {}",
                    taskInfo.activityId(), e.getMessage());
        }
        return taskInfo.activityId();
    }

    @Scheduled(fixedRate = 2000)
    public void checkEnvironmentalGuards() {
        if (activeEnvironmentalTasks.isEmpty()) {
            return;
        }

        List<EnvironmentalTaskInfo> completedTasks = new ArrayList<>();
        Map<String, Map<String, Object>> before = snapshotPlaceAttributes();
        boolean actionAppliedInBatch = false;
        boolean nonLocalActionApplied = false;

        for (EnvironmentalTaskInfo taskInfo : activeEnvironmentalTasks.values()) {
            if (!executionExists(taskInfo.executionId())) {
                log.warn("[EnvironmentalRegistry] Execution {} not found for activity {} | removing stale environmental task",
                        taskInfo.executionId(), taskInfo.activityId());
                completedTasks.add(taskInfo);
                continue;
            }

            boolean guardSatisfied = evaluateGuard(taskInfo.guardExpression(), taskInfo.activityId(), taskInfo.participantId(), taskInfo.executionId());
            if (!guardSatisfied) {
                continue;
            }

            ActionCheckResult actionCheckResult = evaluateActionWithOptionalTimer(taskInfo);
            if (actionCheckResult == ActionCheckResult.WAIT) {
                continue;
            }

            boolean actionApplied = false;
            try {
                Execution execution = runtimeService.createExecutionQuery()
                        .executionId(taskInfo.executionId())
                        .singleResult();
                if (execution == null) {
                    log.warn("[EnvironmentalRegistry] Execution {} ended before action for activity {} | removing stale environmental task",
                            taskInfo.executionId(), taskInfo.activityId());
                    completedTasks.add(taskInfo);
                    continue;
                }
                if (actionCheckResult == ActionCheckResult.TIMEOUT) {
                    runtimeService.setVariableLocal(taskInfo.executionId(), BPMN_ERROR_CODE_VAR, FAILED_ACTION_ERROR_CODE);
                    runtimeService.setVariableLocal(
                            taskInfo.executionId(),
                            BPMN_ERROR_MESSAGE_VAR,
                            String.format("Action '%s' did not become true within timer for activity '%s'",
                                    taskInfo.action(), taskInfo.activityId())
                    );
                } else {
                    // Esecuzione atomica delle modifiche/assegnazioni di stato solo al completamento
                    applyActionAssignments(taskInfo);
                    actionApplied = true;
                    actionAppliedInBatch = true;
                    if (taskInfo.action() == null || !taskInfo.action().contains("myPlace()")) {
                        nonLocalActionApplied = true;
                    }
                }

                runtimeService.signal(taskInfo.executionId());
                completedTasks.add(taskInfo);
                if (actionCheckResult == ActionCheckResult.TIMEOUT) {
                    log.warn("[EnvironmentalRegistry] Action timer expired -> raised '{}' | activity={} | execution={} | action='{}' | timer={}",
                            FAILED_ACTION_ERROR_CODE,
                            taskInfo.activityId(),
                            taskInfo.executionId(),
                            taskInfo.action(),
                            taskInfo.timer());
                } else {
                    log.info("[EnvironmentalRegistry] Guard+Action satisfied -> task completed | activity={} | execution={} | guard='{}' | action='{}'",
                            taskInfo.activityId(),
                            taskInfo.executionId(),
                            taskInfo.guardExpression(),
                            taskInfo.action());
                }
            } catch (Exception e) {
                if (isExecutionNotFoundError(e)) {
                    log.warn("[EnvironmentalRegistry] Execution {} already ended for activity {}. Cleaning up stale task.",
                            taskInfo.executionId(), taskInfo.activityId());
                    completedTasks.add(taskInfo);
                    continue;
                }
                if (e instanceof OptimisticLockingException
                        || (e.getCause() instanceof OptimisticLockingException)) {
                    log.warn("[EnvironmentalRegistry] Concurrent Camunda update for execution {} | actionApplied={}",
                            taskInfo.executionId(), actionApplied);
                    if (actionApplied) {
                        completedTasks.add(taskInfo);
                    }
                    continue;
                }
                log.error("[EnvironmentalRegistry] Failed to signal execution {} for activity {}: {}",
                        taskInfo.executionId(), taskInfo.activityId(), e.getMessage(), e);
            }
        }

        completedTasks.forEach(task -> removeTask(task.executionId(), task.activityId()));
        if (actionAppliedInBatch && (nonLocalActionApplied || !before.equals(snapshotPlaceAttributes()))) {
            environmentChangeNotifier.notifyAllActiveProcessInstances();
        }
    }

    private Map<String, Map<String, Object>> snapshotPlaceAttributes() {
        Map<String, Map<String, Object>> snapshot = new LinkedHashMap<>();
        for (PhysicalPlace place : environmentDataService.getPhysicalPlaces()) {
            snapshot.put(place.getId(), place.getAttributes() == null
                    ? null : new LinkedHashMap<>(place.getAttributes()));
        }
        return snapshot;
    }

    private void applyActionAssignments(EnvironmentalTaskInfo taskInfo) {
        String action = taskInfo.action();
        if (action == null || action.isBlank()) return;

        if (applyForAllZoneAssignment(action, taskInfo)) {
            return;
        }
        if (applyForAllLogicalPlaceAssignment(action, taskInfo)) {
            return;
        }

        String resolvedAction = resolveMyPlace(action, taskInfo.participantId(), taskInfo.activityId());

        String[] statements = resolvedAction.split("\\s*(?:;|&&)\\s*");
        for (String singleStatement : statements) {
            String stmt = singleStatement.trim();
            if (stmt.isEmpty()) continue;

            Matcher itemMatcher = LOGICAL_PLACE_ITEM_ACTION_PATTERN.matcher(stmt);
            if (itemMatcher.matches()) {
                environmentDataService.resolveLogicalPlaceId(itemMatcher.group(1).trim())
                        .flatMap(logicalId -> environmentDataService.getPhysicalPlaces().stream()
                                .filter(place -> environmentDataService.isPhysicalPlaceInLogicalPlace(
                                        place.getId(), logicalId))
                                .findFirst())
                        .ifPresent(place -> executePlaceAttributeSet(
                                place.getId(), itemMatcher.group(2),
                                unquote(itemMatcher.group(3).trim()), taskInfo.activityId()));
                continue;
            }

            if (stmt.contains("=") && !stmt.contains("==") && !stmt.contains("!=") && !stmt.contains(">=") && !stmt.contains("<=")) {
                String[] parts = stmt.split("=", 2);
                String targetAttr = parts[0].trim();
                String rawValue = unquote(parts[1].trim());

                if (targetAttr.contains(".")) {
                    String[] placeAndAttr = targetAttr.split("\\.", 2);
                    executePlaceAttributeSet(placeAndAttr[0].trim(), placeAndAttr[1].trim(), rawValue, taskInfo.activityId());
                }
            } else if (stmt.endsWith("--") || stmt.endsWith("++")) {
                boolean isDecrement = stmt.endsWith("--");
                String targetAttr = stmt.substring(0, stmt.length() - 2).trim();
                if (targetAttr.contains(".")) {
                    String[] placeAndAttr = targetAttr.split("\\.", 2);
                    executePlaceCounterUpdate(placeAndAttr[0].trim(), placeAndAttr[1].trim(), isDecrement, taskInfo.activityId());
                }
            } else {
                executeSpelStatement(stmt, taskInfo.executionId(), taskInfo);
            }
        }

    }

    private boolean applyForAllLogicalPlaceAssignment(String action, EnvironmentalTaskInfo taskInfo) {
        Matcher matcher = FOR_ALL_LOGICAL_PLACE_ASSIGNMENT_PATTERN.matcher(action.trim());
        if (!matcher.matches() || matcher.group(2).contains("myPlace().zone")) {
            return false;
        }

        Optional<String> logicalPlaceId = environmentDataService.resolveLogicalPlaceId(matcher.group(2).trim());
        if (logicalPlaceId.isEmpty()) {
            return false;
        }

        Object value = parseValue(unquote(matcher.group(4).trim()));
        environmentDataService.getPhysicalPlaces().stream()
                .filter(place -> environmentDataService.isPhysicalPlaceInLogicalPlace(
                        place.getId(), logicalPlaceId.get()))
                .forEach(place -> {
                    if (place.getAttributes() != null) {
                        place.getAttributes().put(matcher.group(3), value);
                    }
                });
        return true;
    }

    private boolean applyForAllZoneAssignment(String action, EnvironmentalTaskInfo taskInfo) {
        Matcher matcher = FOR_ALL_ZONE_ASSIGNMENT_PATTERN.matcher(action.trim());
        if (!matcher.matches()) {
            return false;
        }

        String elementVariable = matcher.group(1);
        String attributeKey = matcher.group(2);
        String rawValue = unquote(matcher.group(3).trim());
        String remainingAction = matcher.group(4);
        Optional<String> participantPosition = participantDataService.getParticipant(taskInfo.participantId())
                .map(p -> p.getPosition())
                .filter(position -> position != null && !position.isBlank());

        if (participantPosition.isEmpty()) {
            log.warn("[ENVIRONMENTAL] Cannot resolve myPlace().zone for for-all action | activity={} | participant={}",
                    taskInfo.activityId(), taskInfo.participantId());
            return true;
        }

        List<PhysicalPlace> zonePlaces = environmentDataService
                .getPhysicalPlacesInSameLogicalPlace(participantPosition.get());
        if (zonePlaces.isEmpty()) {
            log.warn("[ENVIRONMENTAL] No physical places found in zone for for-all action | activity={} | position={}",
                    taskInfo.activityId(), participantPosition.get());
            return true;
        }

        Object parsedValue = parseValue(rawValue);
        for (PhysicalPlace place : zonePlaces) {
            if (place.getAttributes() == null) {
                log.warn("[ENVIRONMENTAL] Skipping place '{}' with no attributes for for-all action | activity={}",
                        place.getId(), taskInfo.activityId());
                continue;
            }
            place.getAttributes().put(attributeKey, parsedValue);
            log.info("[ENVIRONMENTAL] For-all assignment executed | variable={} | place='{}' | {}={} | activity={}",
                    elementVariable, place.getId(), attributeKey, rawValue, taskInfo.activityId());
        }
        if (remainingAction != null && !remainingAction.isBlank()) {
            EnvironmentalTaskInfo remainingTask = new EnvironmentalTaskInfo(
                    taskInfo.executionId(),
                    taskInfo.activityId(),
                    taskInfo.guardExpression(),
                    remainingAction.trim(),
                    taskInfo.participantId(),
                    taskInfo.timer()
            );
            applyActionAssignments(remainingTask);
        }
        return true;
    }

    private void executePlaceAttributeSet(String placeRef, String attrKey, String rawValue, String activityId) {
        Optional<PhysicalPlace> placeOpt = environmentDataService.getPhysicalPlace(placeRef);
        if (placeOpt.isPresent() && placeOpt.get().getAttributes() != null) {
            PhysicalPlace place = placeOpt.get();
            Object parsedValue = parseValue(rawValue);
            place.getAttributes().put(attrKey, parsedValue);
            if ("security_status".equalsIgnoreCase(attrKey)) {
                String status = String.valueOf(parsedValue);
                String alarm = "breach".equalsIgnoreCase(status) ? "on" : "safe".equalsIgnoreCase(status) ? "off" : null;
                if (alarm != null) {
                    place.getAttributes().put("alarm", alarm);
                    log.info("[ENVIRONMENTAL] Synchronized alarm with security status | place='{}' | alarm={} | activity={}",
                            placeRef, alarm, activityId);
                }
            }
            log.info("[ENVIRONMENTAL] Assignment executed: set attribute | place='{}' | {}={} | activity={}",
                    placeRef, attrKey, rawValue, activityId);
        }
    }

    private void executePlaceCounterUpdate(String placeRef, String attrKey, boolean isDecrement, String activityId) {
        Optional<PhysicalPlace> placeOpt = environmentDataService.getPhysicalPlace(placeRef);
        if (placeOpt.isPresent() && placeOpt.get().getAttributes() != null) {
            Object currentVal = placeOpt.get().getAttributes().get(attrKey);
            double val = (currentVal instanceof Number) ? ((Number) currentVal).doubleValue() : 0.0;
            val = isDecrement ? val - 1.0 : val + 1.0;
            placeOpt.get().getAttributes().put(attrKey, val);
            log.info("[ENVIRONMENTAL] Assignment executed: updated counter | place='{}' | {}={} | activity={}",
                    placeRef, attrKey, val, activityId);
        }
    }

    /**
     * Executes a SpEL (Spring Expression Language) assignment statement, handles list manipulation (e.g., remove(0), shift()),
     * updates Camunda execution and process variables, and triggers tour recalculation for the participant.
     *
     * @param stmt        the SpEL statement or list removal instruction to execute
     * @param executionId the Camunda process execution ID
     * @param taskInfo    the active environmental task info containing participant context
     */
    private void executeSpelStatement(String stmt, String executionId, EnvironmentalTaskInfo taskInfo) {
        if (!executionExists(executionId)) return;

        Map<String, Object> variables = runtimeService.getVariables(executionId);
        String spelExpression = stmt.trim();
        boolean stateChanged = false;

        // 1. DIRECT AND SAFE HANDLING FOR LIST MUTATIONS (SHIFT / REMOVE(0))
        if (spelExpression.contains(".remove(0)") || spelExpression.contains(".shift()")) {
            String[] parts = spelExpression.split("\\.");
            if (parts.length >= 2) {
                String rootVar = parts[0].replace("#", "").trim();
                String targetListField = parts[1].replace("()", "").trim();

                Object finalValue = variables.get(rootVar);
                boolean updated = false;

                if (finalValue instanceof Map<?, ?> map) {
                    Object listObj = map.get(targetListField);
                    if (listObj instanceof List<?> list && !list.isEmpty()) {
                        List<Object> mutableList = new ArrayList<>(list);
                        mutableList.remove(0);
                        ((Map<String, Object>) map).put(targetListField, mutableList);
                        updated = true;
                    }
                } else if (finalValue instanceof List<?> list && !list.isEmpty()) {
                    List<Object> mutableList = new ArrayList<>(list);
                    mutableList.remove(0);
                    variables.put(rootVar, mutableList);
                    updated = true;
                }

                if (updated) {
                    runtimeService.setVariable(executionId, rootVar, finalValue);
                    processVariableService.setVariable(executionId, rootVar, finalValue);

                    log.info("[ENVIRONMENTAL] Successfully removed index 0 from {}.{} and synced DataObject in execution {}",
                            rootVar, targetListField, executionId);

                    stateChanged = true;
                }
            }
        }

        // 2. STANDARD SPEL PARSING FOR OTHER ASSIGNMENTS AND STATEMENTS
        if (!stateChanged) {
            StandardEvaluationContext context = new StandardEvaluationContext();
            variables.forEach(context::setVariable);

            if (spelExpression.contains(".shift()")) {
                spelExpression = spelExpression.replace(".shift()", ".remove(0)");
            }
            if (spelExpression.contains(".pop()")) {
                spelExpression = spelExpression.replaceAll("(\\w+)\\.pop\\(\\)", "$1.remove($1.size() - 1)");
            }
            if (spelExpression.contains(".length")) {
                spelExpression = spelExpression.replace(".length", ".size()");
            }

            for (String varName : variables.keySet()) {
                if (spelExpression.startsWith(varName + ".")) {
                    spelExpression = "#" + spelExpression;
                    break;
                }
            }

            spelParser.parseExpression(spelExpression).getValue(context);
            for (String varName : variables.keySet()) {
                Object updatedVal = context.lookupVariable(varName);
                if (updatedVal != null) {
                    runtimeService.setVariable(executionId, varName, updatedVal);
                    processVariableService.setVariable(executionId, varName, updatedVal);
                }
            }
        }

        // 3. RECALCULATE AND SYNCHRONIZE PARTICIPANT TOUR UPON STATE UPDATE
        if (!stateChanged && taskInfo != null && taskInfo.participantId() != null) {
            try {
                participantDataService.getParticipant(taskInfo.participantId()).ifPresent(participant -> {
                    TourResponse updatedTour = participantTourService.calculateTour(participant);

                    runtimeService.setVariable(executionId, "targetPlaceIds", updatedTour.getTargetPlaceIds());
                    runtimeService.setVariable(executionId, "navigationPath", updatedTour.getNavigationPath());

                    try {
                        processVariableService.setVariable(executionId, "targetPlaceIds", updatedTour.getTargetPlaceIds());
                        processVariableService.setVariable(executionId, "navigationPath", updatedTour.getNavigationPath());
                    } catch (Exception ignored) {
                    }

                    log.info("[ENVIRONMENTAL] Recalculated and synchronized tour for participant '{}' in execution {}. New targets: {}",
                            participant.getId(), executionId, updatedTour.getTargetPlaceIds());
                });
            } catch (Exception e) {
                log.error("[ENVIRONMENTAL] Failed to recalculate participant tour after SpEL execution: {}", e.getMessage(), e);
            }
        }
    }

    private boolean executionExists(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return false;
        }
        return runtimeService.createExecutionQuery().executionId(executionId).singleResult() != null;
    }

    private boolean isExecutionNotFoundError(Exception e) {
        Throwable current = e;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase();
                if (normalized.contains("doesn't exist")
                        || normalized.contains("execution is null")
                        || normalized.contains("has no current activity")
                        || normalized.contains("no current activity")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean evaluateGuard(String guardExpression, String activityId, String participantId, String executionId) {
        if (guardExpression == null || guardExpression.isBlank()) {
            log.info("[ENVIRONMENTAL] Empty guard expression for activity {} -> auto-pass", activityId);
            return true;
        }

        String resolvedExpression = resolveMyPlace(guardExpression, participantId, activityId);
        if (guardExpression.contains("myPlace()") && resolvedExpression.contains("myPlace()")) {
            log.debug("[ENVIRONMENTAL] Waiting for participant position to resolve myPlace() for activity {} | participantId={}",
                    activityId, participantId);
            return false;
        }

        Matcher matcher = GUARD_PATTERN.matcher(resolvedExpression.trim());
        if (!matcher.matches()) {
            log.warn("[ENVIRONMENTAL] Invalid guard format for activity {}: '{}'", activityId, guardExpression);
            return false;
        }

        String reference = matcher.group(1).trim();
        String attributeKey = matcher.group(2);
        String operator = matcher.group(3);
        String expectedRaw = unquote(matcher.group(4).trim());

        // participant.position == placeRef notation
        if ("position".equals(attributeKey)) {
            return evaluateParticipantPosition(reference, operator, expectedRaw, activityId, executionId);
        }

        Optional<String> logicalPlaceId = environmentDataService.resolveLogicalPlaceId(reference);
        if (logicalPlaceId.isPresent()) {
            Optional<Object> logicalGuardValue = resolveLogicalPlaceGuardValue(logicalPlaceId.get(), attributeKey);
            if (logicalGuardValue.isPresent()) {
                boolean result = compare(logicalGuardValue.get(), operator, expectedRaw);
                log.debug("[ENVIRONMENTAL] Logical guard evaluation | activity={} | logical='{}' | attr='{}' | actual='{}' | op='{}' | expected='{}' -> {}",
                        activityId, logicalPlaceId.get(), attributeKey, logicalGuardValue.get(), operator, expectedRaw, result);
                return result;
            }
        }

        Optional<Object> actualValueOpt = environmentDataService.getPhysicalPlaceAttribute(reference, attributeKey);
        if (actualValueOpt.isEmpty()) {
            log.debug("[ENVIRONMENTAL] Attribute '{}.{}' not found for activity {}", reference, attributeKey, activityId);
            return false;
        }

        Object actualValue = actualValueOpt.get();
        boolean result = compare(actualValue, operator, expectedRaw);

        log.debug("[ENVIRONMENTAL] Guard evaluation | activity={} | expr='{}' | actual='{}' -> {}",
                activityId, resolvedExpression, actualValue, result);

        return result;
    }

    private boolean evaluateParticipantPosition(String participantRef, String operator, String expectedPlaceRef, String activityId, String executionId) {
        String resolvedParticipantRef = resolveParticipantReference(executionId, participantRef);

        Optional<String> currentPositionOpt = participantDataService.getParticipant(resolvedParticipantRef)
                .map(p -> p.getPosition());

        if (currentPositionOpt.isEmpty() || currentPositionOpt.get() == null) {
            log.debug("[ENVIRONMENTAL] Position check: participant '{}' not found or has no position for activity {}",
                    participantRef, activityId);
            return false;
        }

        String currentPosition = currentPositionOpt.get();

        Optional<String> resolvedLogicalExpected = environmentDataService.resolveLogicalPlaceId(expectedPlaceRef);
        if (resolvedLogicalExpected.isPresent()) {
            boolean inLogicalPlace = environmentDataService.isPhysicalPlaceInLogicalPlace(currentPosition, resolvedLogicalExpected.get());
            boolean result = switch (operator) {
                case "==" -> inLogicalPlace;
                case "!=" -> !inLogicalPlace;
                default -> false;
            };

            log.debug("[ENVIRONMENTAL] Position guard (logical) | activity={} | participant='{}' | position='{}' | op='{}' | expected='{}' -> {}",
                    activityId, resolvedParticipantRef, currentPosition, operator, resolvedLogicalExpected.get(), result);

            return result;
        }

        // Resolve right-hand side place reference to canonical id (by id or name)
        String resolvedExpected = environmentDataService.resolvePhysicalPlaceId(expectedPlaceRef)
                .or(() -> environmentDataService.resolveLogicalPlaceId(expectedPlaceRef))
                .orElse(expectedPlaceRef);

        // Resolve participant's current position to canonical id as well
        String resolvedPosition = environmentDataService.resolvePhysicalPlaceId(currentPosition)
                .orElse(currentPosition);

        boolean result = compare(resolvedPosition, operator, resolvedExpected);

        log.debug("[ENVIRONMENTAL] Position guard | activity={} | participant='{}' | position='{}' | op='{}' | expected='{}' -> {}",
                activityId, resolvedParticipantRef, resolvedPosition, operator, resolvedExpected, result);

        return result;
    }

    private String resolveParticipantReference(String executionId, String participantRef) {
        if (participantRef == null || participantRef.isBlank() || executionId == null || executionId.isBlank()) {
            return participantRef;
        }

        try {
            Execution execution = runtimeService.createExecutionQuery()
                    .executionId(executionId)
                    .singleResult();
            if (execution == null || execution.getProcessInstanceId() == null) {
                return participantRef;
            }

            ProcessInstance processInstance = runtimeService.createProcessInstanceQuery()
                    .processInstanceId(execution.getProcessInstanceId())
                    .singleResult();
            if (processInstance == null || processInstance.getProcessDefinitionId() == null) {
                return participantRef;
            }

            return participantService.resolveParticipantId(processInstance.getProcessDefinitionId(), participantRef);
        } catch (Exception e) {
            log.debug("[ENVIRONMENTAL] Could not resolve participant reference '{}' for execution {}",
                    participantRef, executionId, e);
            return participantRef;
        }
    }

    private String resolveMyPlace(String expression, String participantId, String activityId) {
        if (expression == null || !expression.contains("myPlace()")) {
            return expression;
        }
        if (participantId == null) {
            log.warn("[ENVIRONMENTAL] myPlace() used but no participantId available for activity {}", activityId);
            return expression;
        }
        return participantDataService.getParticipant(participantId)
                .map(p -> {
                    String pos = p.getPosition();
                    if (pos == null) {
                        log.warn("[ENVIRONMENTAL] myPlace() used but participant '{}' has no position for activity {}", participantId, activityId);
                        return expression;
                    }
                    log.debug("[ENVIRONMENTAL] Resolved myPlace() -> '{}' for participant '{}' activity {}",
                            pos, participantId, activityId);
                    return expression.replace("myPlace()", pos);
                })
                .orElseGet(() -> {
                    log.warn("[ENVIRONMENTAL] myPlace() used but participant '{}' not found for activity {}", participantId, activityId);
                    return expression;
                });
    }

    private boolean compare(Object actualValue, String operator, String expectedRaw) {
        if (actualValue == null) {
            return false;
        }

        String actualText = String.valueOf(actualValue).trim();

        Double actualNumber = toNumber(actualText);
        Double expectedNumber = toNumber(expectedRaw);

        if (actualNumber != null && expectedNumber != null) {
            return switch (operator) {
                case "==" -> Double.compare(actualNumber, expectedNumber) == 0;
                case "!=" -> Double.compare(actualNumber, expectedNumber) != 0;
                case ">" -> actualNumber > expectedNumber;
                case "<" -> actualNumber < expectedNumber;
                case ">=" -> actualNumber >= expectedNumber;
                case "<=" -> actualNumber <= expectedNumber;
                default -> false;
            };
        }

        return switch (operator) {
            case "==" -> actualText.equalsIgnoreCase(expectedRaw);
            case "!=" -> !actualText.equalsIgnoreCase(expectedRaw);
            default -> false;
        };
    }

    private Double toNumber(String value) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String unquote(String raw) {
        if ((raw.startsWith("\"") && raw.endsWith("\"")) || (raw.startsWith("'") && raw.endsWith("'"))) {
            return raw.substring(1, raw.length() - 1).trim();
        }
        return raw;
    }

    private Optional<Object> resolveLogicalPlaceGuardValue(String logicalPlaceId, String attributeKey) {
        if (attributeKey == null || attributeKey.isBlank()) {
            return Optional.empty();
        }

        int count = environmentDataService.countPhysicalPlacesInLogicalPlace(logicalPlaceId);
        return switch (attributeKey.trim().toLowerCase()) {
            case "empty", "isempty" -> Optional.of(count == 0);
            case "nonempty", "isnotempty" -> Optional.of(count > 0);
            case "count", "size" -> Optional.of(count);
            default -> Optional.empty();
        };
    }

    private boolean evaluateActionGuard(String action,
                                        String activityId,
                                        String participantId,
                                        String executionId,
                                        boolean notifyParticipant) {
        if (action == null || action.isBlank()) {
            log.debug("[ENVIRONMENTAL] Empty action for activity {} -> action-check auto-pass", activityId);
            return true;
        }

        String resolvedAction = resolveMyPlace(action, participantId, activityId);

        if (action.contains("myPlace()") && resolvedAction.contains("myPlace()")) {
            log.debug("[ENVIRONMENTAL] Waiting for participant position to resolve myPlace() for activity {}", activityId);
            return false;
        }

        try {
            String[] statements = resolvedAction.split("\\s*(?:;|&&)\\s*");
            for (String singleStatement : statements) {
                String stmt = singleStatement.trim();
                if (stmt.isEmpty()) continue;

                boolean stmtSuccess = executeSingleActionStatement(stmt, activityId);
                if (!stmtSuccess) {
                    return false;
                }
            }
            return true;

        } catch (Exception e) {
            log.warn("[ENVIRONMENTAL] Dynamic execution failed for action '{}' on activity {}: {}",
                    action, activityId, e.getMessage());
            return false;
        }
    }

    private boolean executeSingleActionStatement(String stmt, String activityId) {
        Matcher matcher = GUARD_PATTERN.matcher(stmt);
        if (matcher.matches()) {
            String reference = matcher.group(1).trim();
            String attributeKey = matcher.group(2);
            String operator = matcher.group(3);
            String expectedRaw = unquote(matcher.group(4).trim());

            Optional<Object> actualValueOpt = environmentDataService.getPhysicalPlaceAttribute(reference, attributeKey);
            if (actualValueOpt.isPresent()) {
                boolean result = compare(actualValueOpt.get(), operator, expectedRaw);
                log.debug("[ENVIRONMENTAL] Dynamic action check statement | activity={} | stmt='{}' -> {}", activityId, stmt, result);
                return result;
            }
            return false;
        }
        return true;
    }

    private Object parseValue(String raw) {
        if ("true".equalsIgnoreCase(raw)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(raw)) return Boolean.FALSE;
        Double num = toNumber(raw);
        if (num != null) return num;
        return raw;
    }

    /**
     * Dedicated action handler for turning lights on.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean turnLightsOn(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyTurnLightsOn(executionId, participantId);
        }
        return isTurnLightsOnSatisfied(activityId, participantId);
    }

    /**
     * Dedicated action handler for turning lights off.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean turnLightsOff(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyTurnLightsOff(executionId, participantId);
        }
        return isTurnLightsOffSatisfied(activityId, participantId);
    }

    /**
     * Dedicated action handler for room cleaning.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean cleanRoom(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyCleanRoom(executionId, participantId);
        }
        return isCleanRoomSatisfied(activityId, participantId);
    }

    /**
     * Dedicated action handler for room checking.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean checkRoom(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyCheckRoom(executionId, participantId);
        }
        return isCheckRoomSatisfied(activityId, participantId);
    }

    /**
     * Dedicated action handler for vehicle status check.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean checkVehicle(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyCheckVehicle(executionId, participantId);
        }
        return isCheckVehicleSatisfied(activityId, participantId);
    }

    /**
     * Dedicated action handler for vehicle fixing.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean fixVehicle(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyFixVehicle(executionId, participantId);
        }
        return isFixVehicleSatisfied(activityId, participantId);
    }

    /**
     * Dedicated action handler for area preparation before planting.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean prepareArea(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyPrepareArea(executionId, participantId);
        }
        return isPrepareAreaSatisfied(activityId, participantId);
    }

    private void notifyTurnLightsOn(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "turnLightsOn", "Turn the lights on");
    }

    private boolean isTurnLightsOnSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().lights == on", activityId + "#action:turnLightsOn", participantId, null);
    }

    private void notifyTurnLightsOff(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "turnLightsOff", "Turn the lights off");
    }

    private boolean isTurnLightsOffSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().lights == off", activityId + "#action:turnLightsOff", participantId, null);
    }

    private void notifyCleanRoom(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "cleanRoom", "Clean the room");
    }

    private boolean isCleanRoomSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().state == clean", activityId + "#action:cleanRoom", participantId, null);
    }

    private void notifyCheckRoom(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "checkRoom", "Check the room");
    }

    private boolean isCheckRoomSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().state != null", activityId + "#action:checkRoom", participantId, null);
    }

    private void notifyCheckVehicle(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "checkVehicle", "Report the vehicle state");
    }

    private boolean isCheckVehicleSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().state != null", activityId + "#action:checkVehicle", participantId, null);
    }

    private void notifyFixVehicle(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "fixVehicle", "Fix the vehicle");
    }

    private boolean isFixVehicleSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().state == available", activityId + "#action:fixVehicle", participantId, null);
    }

    /**
     * Dedicated action handler for fire extinguishing.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean extinguishFire(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyExtinguishFire(executionId, participantId);
        }
        return isExtinguishFireSatisfied(activityId, participantId);
    }

    private void notifyExtinguishFire(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "extinguishFire", "Extinguish the fire");
    }

    private boolean isExtinguishFireSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().fire == false", activityId + "#action:extinguishFire", participantId, null);
    }

    /**
     * assessAllDirty is a system action with no participant notification.
     * Execute mode marks state=dirty for place1...place16 and completes immediately.
     */
    private boolean assessAllDirty(String activityId, String executionId, boolean execute) {
        if (!execute) {
            return true;
        }

        int updated = 0;
        for (int i = 1; i <= 16; i++) {
            String placeId = "place" + i;
            environmentDataService.getPhysicalPlace(placeId).ifPresent(place -> {
                if (place.getAttributes() != null) {
                    place.getAttributes().put("state", "dirty");
                }
            });

            if (environmentDataService.getPhysicalPlace(placeId)
                    .map(p -> p.getAttributes() != null && "dirty".equals(String.valueOf(p.getAttributes().get("state"))))
                    .orElse(false)) {
                updated++;
            }
        }

        log.info("[ENVIRONMENTAL] assessAllDirty executed | activity={} | execution={} | updatedPlaces={}",
                activityId, executionId, updated);
        return true;
    }

    /**
     * startEmergency is a system action with no participant notification.
     * Execute mode sets alarm=true and emergency=true for all physical places that currently
     * belong to the logical place "Fire Areas", then completes immediately.
     */
    private boolean startEmergency(String activityId, String executionId, boolean execute) {
        if (!execute) {
            return true;
        }

        Optional<String> fireAreasLogicalIdOpt = environmentDataService.resolveLogicalPlaceId("Fire Areas");
        if (fireAreasLogicalIdOpt.isEmpty()) {
            log.warn("[ENVIRONMENTAL] startEmergency executed but logical place 'Fire Areas' was not found | activity={} | execution={}",
                    activityId, executionId);
            return true;
        }

        String fireAreasLogicalId = fireAreasLogicalIdOpt.get();
        int matchedPlaces = 0;
        int updatedPlaces = 0;

        for (PhysicalPlace place : environmentDataService.getPhysicalPlaces()) {
            if (place == null || place.getId() == null || place.getId().isBlank()) {
                continue;
            }

            if (!environmentDataService.isPhysicalPlaceInLogicalPlace(place.getId(), fireAreasLogicalId)) {
                continue;
            }

            matchedPlaces++;
            if (place.getAttributes() == null) {
                log.debug("[ENVIRONMENTAL] startEmergency: place '{}' has no attributes map - skipping", place.getId());
                continue;
            }

            place.getAttributes().put("alarm", true);
            place.getAttributes().put("emergency", true);
            updatedPlaces++;
        }

        log.info("[ENVIRONMENTAL] startEmergency executed | activity={} | execution={} | logicalPlace='{}' | matchedPlaces={} | updatedPlaces={} | alarm=true | emergency=true",
                activityId, executionId, fireAreasLogicalId, matchedPlaces, updatedPlaces);
        return true;
    }

    /**
     * endEmergency is a system action with no participant notification.
     * Execute mode sets alarm=false for all physical places that currently belong
     * to the logical place "Emergency Areas", then completes immediately.
     */
    private boolean endEmergency(String activityId, String executionId, boolean execute) {
        if (!execute) {
            return true;
        }

        Optional<String> emergencyAreasLogicalIdOpt = environmentDataService.resolveLogicalPlaceId("Emergency Areas");
        if (emergencyAreasLogicalIdOpt.isEmpty()) {
            log.warn("[ENVIRONMENTAL] endEmergency executed but logical place 'Emergency Areas' was not found | activity={} | execution={}",
                    activityId, executionId);
            return true;
        }

        String emergencyAreasLogicalId = emergencyAreasLogicalIdOpt.get();
        int matchedPlaces = 0;
        int updatedPlaces = 0;

        for (PhysicalPlace place : environmentDataService.getPhysicalPlaces()) {
            if (place == null || place.getId() == null || place.getId().isBlank()) {
                continue;
            }

            if (!environmentDataService.isPhysicalPlaceInLogicalPlace(place.getId(), emergencyAreasLogicalId)) {
                continue;
            }

            matchedPlaces++;
            if (place.getAttributes() == null) {
                log.debug("[ENVIRONMENTAL] endEmergency: place '{}' has no attributes map - skipping", place.getId());
                continue;
            }

            place.getAttributes().put("alarm", false);
            updatedPlaces++;
        }

        log.info("[ENVIRONMENTAL] endEmergency executed | activity={} | execution={} | logicalPlace='{}' | matchedPlaces={} | updatedPlaces={} | alarm=false",
                activityId, executionId, emergencyAreasLogicalId, matchedPlaces, updatedPlaces);
        return true;
    }

    private void notifyPrepareArea(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "prepareArea", "Prepare the area for planting");
    }

    private boolean isPrepareAreaSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().state == crop", activityId + "#action:prepareArea", participantId, null);
    }

    /**
     * Dedicated action handler for planting the current area.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean plantArea(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyPlantArea(executionId, participantId);
        }
        return isPlantAreaSatisfied(activityId, participantId);
    }

    private void notifyPlantArea(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "plantArea", "Plant in that area");
    }

    private boolean isPlantAreaSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().state == planted", activityId + "#action:plantArea", participantId, null);
    }

    /**
     * Dedicated action handler for watering the current area.
     * Notification and guard evaluation are intentionally separate and ordered.
     */
    private boolean waterArea(String activityId, String participantId, String executionId, boolean notifyParticipant) {
        if (notifyParticipant) {
            notifyWaterArea(executionId, participantId);
        }
        return isWaterAreaSatisfied(activityId, participantId);
    }

    private void notifyWaterArea(String executionId, String participantId) {
        notifyParticipantAction(executionId, participantId, "waterArea", "Water that area");
    }

    private boolean isWaterAreaSatisfied(String activityId, String participantId) {
        return evaluateGuard("myPlace().dry == false", activityId + "#action:waterArea", participantId, null);
    }

    /**
     * leaveRoom is a system action.
     * Read-only checks must not mutate state; execution clears the current place state on a
     * best-effort basis and always completes the task.
     */
    private boolean leaveRoom(String activityId, String participantId, boolean execute) {
        if (!execute) {
            log.debug("[ENVIRONMENTAL] leaveRoom check-only (no side effects) | activity={} | participant={}",
                    activityId, participantId);
            return true;
        }

        // Execute path — best-effort cleanup, always returns true.
        if (participantId == null || participantId.isBlank()) {
            log.warn("[ENVIRONMENTAL] leaveRoom: participantId missing for activity {} — completing without cleanup", activityId);
            return true;
        }

        String placeRef = participantDataService.getParticipant(participantId)
                .map(p -> p.getPosition())
                .orElse(null);

        if (placeRef != null && !placeRef.isBlank()) {
            String placeId = environmentDataService.resolvePhysicalPlaceId(placeRef).orElse(placeRef);
            environmentDataService.getPhysicalPlace(placeId).ifPresentOrElse(
                    place -> {
                        if (place.getAttributes() != null) {
                            place.getAttributes().put("state", null);
                            place.getAttributes().put("occupied", false);
                            log.info("[ENVIRONMENTAL] leaveRoom executed | activity={} | participant={} | place={} | state=null | occupied=false",
                                    activityId, participantId, place.getId());
                        } else {
                            log.debug("[ENVIRONMENTAL] leaveRoom: place '{}' has no attributes map — skipping | activity={}",
                                    placeId, activityId);
                        }
                    },
                    () -> log.info("[ENVIRONMENTAL] leaveRoom: place '{}' not found — skipping | activity={} | participant={}",
                            placeId, activityId, participantId)
            );
        } else {
            log.info("[ENVIRONMENTAL] leaveRoom: participant '{}' has no current position — skipping state update | activity={}",
                    participantId, activityId);
        }

        return true;
    }

    /**
     * occupyRoom is a system action.
     * Check-only mode has no side effects and always returns true.
     * Execute mode sets occupied=true on the participant's current place.
     */
    private boolean occupyRoom(String activityId, String participantId, boolean execute) {
        if (!execute) {
            log.debug("[ENVIRONMENTAL] occupyRoom check-only (no side effects) | activity={} | participant={}",
                    activityId, participantId);
            return true;
        }

        if (participantId == null || participantId.isBlank()) {
            log.warn("[ENVIRONMENTAL] occupyRoom: participantId missing for activity {} — completing without update", activityId);
            return true;
        }

        String placeRef = participantDataService.getParticipant(participantId)
                .map(p -> p.getPosition())
                .orElse(null);

        if (placeRef != null && !placeRef.isBlank()) {
            String placeId = environmentDataService.resolvePhysicalPlaceId(placeRef).orElse(placeRef);
            environmentDataService.getPhysicalPlace(placeId).ifPresentOrElse(
                    place -> {
                        if (place.getAttributes() != null) {
                            place.getAttributes().put("occupied", true);
                            log.info("[ENVIRONMENTAL] occupyRoom executed | activity={} | participant={} | place={} | occupied=true",
                                    activityId, participantId, place.getId());
                        } else {
                            log.debug("[ENVIRONMENTAL] occupyRoom: place '{}' has no attributes map — skipping | activity={}",
                                    placeId, activityId);
                        }
                    },
                    () -> log.info("[ENVIRONMENTAL] occupyRoom: place '{}' not found — skipping | activity={} | participant={}",
                            placeId, activityId, participantId)
            );
        } else {
            log.info("[ENVIRONMENTAL] occupyRoom: participant '{}' has no current position — skipping | activity={}",
                    participantId, activityId);
        }

        return true;
    }

    /**
     * rentVehicle is a system action.
     * Check-only mode has no side effects and always returns true.
     * Execute mode sets taken=false and state=null on the participant's current place.
     */
    private boolean rentVehicle(String activityId, String participantId, boolean execute) {
        if (!execute) {
            log.debug("[ENVIRONMENTAL] rentVehicle check-only (no side effects) | activity={} | participant={}",
                    activityId, participantId);
            return true;
        }

        if (participantId == null || participantId.isBlank()) {
            log.warn("[ENVIRONMENTAL] rentVehicle: participantId missing for activity {} — completing without update", activityId);
            return true;
        }

        String placeRef = participantDataService.getParticipant(participantId)
                .map(p -> p.getPosition())
                .orElse(null);

        if (placeRef != null && !placeRef.isBlank()) {
            String placeId = environmentDataService.resolvePhysicalPlaceId(placeRef).orElse(placeRef);
            environmentDataService.getPhysicalPlace(placeId).ifPresentOrElse(
                    place -> {
                        if (place.getAttributes() != null) {
                            place.getAttributes().put("taken", false);
                            place.getAttributes().put("state", null);
                            log.info("[ENVIRONMENTAL] rentVehicle executed | activity={} | participant={} | place={} | taken=false | state=null",
                                    activityId, participantId, place.getId());
                        } else {
                            log.debug("[ENVIRONMENTAL] rentVehicle: place '{}' has no attributes map — skipping | activity={}",
                                    placeId, activityId);
                        }
                    },
                    () -> log.info("[ENVIRONMENTAL] rentVehicle: place '{}' not found — skipping | activity={} | participant={}",
                            placeId, activityId, participantId)
            );
        } else {
            log.info("[ENVIRONMENTAL] rentVehicle: participant '{}' has no current position — skipping | activity={}",
                    participantId, activityId);
        }

        return true;
    }

    /**
     * leaveVehicle is a system action.
     * Check-only mode has no side effects and always returns true.
     * Execute mode sets taken=true on the participant's current place.
     */
    private boolean leaveVehicle(String activityId, String participantId, boolean execute) {
        if (!execute) {
            log.debug("[ENVIRONMENTAL] leaveVehicle check-only (no side effects) | activity={} | participant={}",
                    activityId, participantId);
            return true;
        }

        if (participantId == null || participantId.isBlank()) {
            log.warn("[ENVIRONMENTAL] leaveVehicle: participantId missing for activity {} — completing without update", activityId);
            return true;
        }

        String placeRef = participantDataService.getParticipant(participantId)
                .map(p -> p.getPosition())
                .orElse(null);

        if (placeRef != null && !placeRef.isBlank()) {
            String placeId = environmentDataService.resolvePhysicalPlaceId(placeRef).orElse(placeRef);
            environmentDataService.getPhysicalPlace(placeId).ifPresentOrElse(
                    place -> {
                        if (place.getAttributes() != null) {
                            place.getAttributes().put("taken", true);
                            log.info("[ENVIRONMENTAL] leaveVehicle executed | activity={} | participant={} | place={} | taken=true",
                                    activityId, participantId, place.getId());
                        } else {
                            log.debug("[ENVIRONMENTAL] leaveVehicle: place '{}' has no attributes map — skipping | activity={}",
                                    placeId, activityId);
                        }
                    },
                    () -> log.info("[ENVIRONMENTAL] leaveVehicle: place '{}' not found — skipping | activity={} | participant={}",
                            placeId, activityId, participantId)
            );
        } else {
            log.info("[ENVIRONMENTAL] leaveVehicle: participant '{}' has no current position — skipping | activity={}",
                    participantId, activityId);
        }

        return true;
    }

    private void notifyParticipantAction(String executionId,
                                         String participantId,
                                         String actionKey,
                                         String message) {
        if (executionId == null || executionId.isBlank() || participantId == null || participantId.isBlank()) {
            return;
        }

        String dedupKey = executionId + ":" + actionKey.toLowerCase();
        if (sentActionNotifications.putIfAbsent(dedupKey, Boolean.TRUE) != null) {
            return;
        }

        String businessKey = resolveBusinessKeyForExecution(executionId);
        if (businessKey == null || businessKey.isBlank()) {
            log.warn("[ENVIRONMENTAL] Cannot notify participant '{}' for action '{}' because businessKey is unavailable (execution={})",
                    participantId, actionKey, executionId);
            return;
        }

        String userId = userParticipantMappingService.getUserForParticipant(businessKey, participantId);
        if (userId == null || userId.isBlank()) {
            log.info("[ENVIRONMENTAL] Participant '{}' has no mapped user for businessKey '{}' (action='{}')",
                    participantId, businessKey, actionKey);
            return;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("executionId", executionId);
        payload.put("participantId", participantId);
        payload.put("action", actionKey);
        payload.put("message", message);

        webSocketSessionManager.broadcastToUser(
                userId,
                GpsResponse.success("ACTION_REQUIRED", message, payload),
                null
        );

        log.info("[ENVIRONMENTAL] Sent action notification | userId={} | participantId={} | action={} | execution={}",
                userId, participantId, actionKey, executionId);
    }

    private String resolveBusinessKeyForExecution(String executionId) {
        try {
            Execution execution = runtimeService.createExecutionQuery()
                    .executionId(executionId)
                    .singleResult();
            if (execution == null || execution.getProcessInstanceId() == null) {
                return null;
            }

            ProcessInstance processInstance = runtimeService.createProcessInstanceQuery()
                    .processInstanceId(execution.getProcessInstanceId())
                    .singleResult();
            return processInstance != null ? processInstance.getBusinessKey() : null;
        } catch (Exception e) {
            log.warn("[ENVIRONMENTAL] Failed to resolve businessKey for execution {}: {}", executionId, e.getMessage());
            return null;
        }
    }

    private void clearNotificationMarkersForExecution(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return;
        }
        String prefix = executionId + ":";
        for (String key : new HashSet<>(sentActionNotifications.keySet())) {
            if (key.startsWith(prefix)) {
                sentActionNotifications.remove(key);
            }
        }
    }

    private String toHumanReadableAction(String action) {
        if (action == null || action.isBlank()) {
            return "Action not specified";
        }

        return switch (action.trim().toLowerCase()) {
            case "turnlightson" -> "Turn the lights on";
            case "turnlightsoff" -> "Turn the lights off";
            case "cleanroom" -> "Clean the room";
            case "checkroom" -> "Check the room";
            case "checkvehicle" -> "Report the vehicle state";
            case "fixvehicle" -> "Fix the vehicle";
            case "assessalldirty" -> "Assess all rooms as dirty";
            case "startemergency" -> "Start emergency";
            case "endemergency" -> "End emergency";
            case "extinguishfire" -> "Extinguish the fire";
            case "preparearea" -> "Prepare the area for planting";
            case "plantarea" -> "Plant in that area";
            case "waterarea" -> "Water that area";
            case "leaveroom" -> "Leave the room";
            case "occupyroom" -> "Occupy the room";
            case "rentvehicle" -> "Rent the vehicle";
            case "leavevehicle" -> "Leave the vehicle";
            default -> "Execute action: " + action;
        };
    }

    private ActionCheckResult evaluateActionWithOptionalTimer(EnvironmentalTaskInfo taskInfo) {
        String action = taskInfo.action();
        String executionId = taskInfo.executionId();
        String activityId = taskInfo.activityId();

        // Timer is meaningful only when an action is configured.
        if (action == null || action.isBlank()) {
            actionTimerStartByExecutionId.remove(executionId);
            return ActionCheckResult.SATISFIED;
        }

        boolean actionSatisfied = evaluateActionGuard(
                action,
                activityId,
                taskInfo.participantId(),
                executionId,
                true
        );
        if (actionSatisfied) {
            actionTimerStartByExecutionId.remove(executionId);
            clearNotificationMarkersForExecution(executionId);
            return ActionCheckResult.SATISFIED;
        }

        Double timerSeconds = taskInfo.timer();
        if (timerSeconds == null || timerSeconds <= 0) {
            return ActionCheckResult.WAIT;
        }

        long startTime = actionTimerStartByExecutionId.computeIfAbsent(executionId, ignored -> {
            long now = System.currentTimeMillis();
            log.info("[EnvironmentalRegistry] Action timer started | activity={} | execution={} | action='{}' | timer={}s",
                    activityId, executionId, action, timerSeconds);
            return now;
        });

        long timeoutMillis = Math.round(timerSeconds * 1000.0d);
        long elapsed = System.currentTimeMillis() - startTime;

        if (elapsed >= timeoutMillis) {
            actionTimerStartByExecutionId.remove(executionId);
            return ActionCheckResult.TIMEOUT;
        }

        return ActionCheckResult.WAIT;
    }

    private enum ActionCheckResult {
        SATISFIED,
        WAIT,
        TIMEOUT
    }
}
