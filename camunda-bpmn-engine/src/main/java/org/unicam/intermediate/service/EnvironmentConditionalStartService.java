package org.unicam.intermediate.service;

import lombok.extern.slf4j.Slf4j;
import org.camunda.bpm.engine.RepositoryService;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.repository.ProcessDefinition;
import org.camunda.bpm.engine.runtime.ProcessInstance;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.camunda.bpm.model.bpmn.instance.Collaboration;
import org.camunda.bpm.model.bpmn.instance.ExtensionElements;
import org.camunda.bpm.model.bpmn.instance.Participant;
import org.camunda.bpm.model.bpmn.instance.Process;
import org.camunda.bpm.model.bpmn.instance.StartEvent;
import org.camunda.bpm.model.xml.instance.DomElement;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.unicam.intermediate.service.environmental.EnvironmentDataService;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Starts process instances when a StartEvent defines a space:guard condition
 * that becomes true against the current environment model.
 */
@Service
@Slf4j
public class EnvironmentConditionalStartService {

    private static final String SPACE_NS = "http://space";
    private static final String GUARD_LOCAL_NAME = "guard";
    private static final String DEFAULT_CONDITIONAL_START_BUSINESS_KEY = "a";

    private final RepositoryService repositoryService;
    private final RuntimeService runtimeService;
    private final SequenceFlowGuardEvaluator sequenceFlowGuardEvaluator;
    private final EnvironmentDataService environmentDataService;

    private final Map<String, Boolean> lastSatisfiedByStartKey = new ConcurrentHashMap<>();

    public EnvironmentConditionalStartService(RepositoryService repositoryService,
                                              RuntimeService runtimeService,
                                              SequenceFlowGuardEvaluator sequenceFlowGuardEvaluator,
                                              EnvironmentDataService environmentDataService) {
        this.repositoryService = repositoryService;
        this.runtimeService = runtimeService;
        this.sequenceFlowGuardEvaluator = sequenceFlowGuardEvaluator;
        this.environmentDataService = environmentDataService;
    }

    @Scheduled(fixedRate = 2000)
    public void evaluateConditionalStarts() {
        for (ProcessDefinition definition : repositoryService.createProcessDefinitionQuery().latestVersion().active().list()) {
            evaluateProcessDefinition(definition);
        }
    }

    private void evaluateProcessDefinition(ProcessDefinition definition) {
        BpmnModelInstance modelInstance = repositoryService.getBpmnModelInstance(definition.getId());
        if (modelInstance == null) {
            return;
        }

        for (StartEvent startEvent : modelInstance.getModelElementsByType(StartEvent.class)) {
            if (!(startEvent.getParentElement() instanceof Process)) {
                continue;
            }

            Process parentProcess = (Process) startEvent.getParentElement();
            if (!definition.getKey().equals(parentProcess.getId())) {
                continue;
            }

            String guardExpression = extractGuard(startEvent.getExtensionElements());
            if (guardExpression == null || guardExpression.isBlank()) {
                continue;
            }

            if (isEmptyBreachedArtworksGuard(guardExpression)) {
                int breachedCount = environmentDataService.countPhysicalPlacesInLogicalPlace("Breached Artworks");
                if (breachedCount == 0) {
                    lastSatisfiedByStartKey.put(definition.getId() + ":" + startEvent.getId(), false);
                    continue;
                }
            }

            String startKey = definition.getId() + ":" + startEvent.getId();
            boolean wasSatisfied = lastSatisfiedByStartKey.getOrDefault(startKey, false);
            boolean isSatisfied = sequenceFlowGuardEvaluator.evaluateAdHocGuard(
                    definition.getId(),
                    startEvent.getId(),
                    guardExpression,
                    null
            );

            if (isSatisfied && !wasSatisfied) {
                if (hasMultiInstanceParticipant(modelInstance, definition.getKey())) {
                    Set<String> collaborationBusinessKeys = findCollaborationBusinessKeys(modelInstance);

                    if (!collaborationBusinessKeys.isEmpty()) {
                        for (String businessKey : collaborationBusinessKeys) {
                            long activeForBusinessKey = runtimeService.createProcessInstanceQuery()
                                    .processDefinitionKey(definition.getKey())
                                    .processInstanceBusinessKey(businessKey)
                                    .active()
                                    .count();

                            if (activeForBusinessKey == 0) {
                                startConditionalProcess(definition, startEvent, guardExpression, businessKey);
                            }
                        }
                    } else {
                        startSingleConditionalProcessIfNeeded(definition, startEvent, guardExpression);
                    }
                } else {
                    startSingleConditionalProcessIfNeeded(definition, startEvent, guardExpression);
                }
            }

            lastSatisfiedByStartKey.put(startKey, isSatisfied);
        }
    }

    /**
     * Checks if the given process definition has any participants that are multi-instance and associated with the specified process definition key.
     * @param modelInstance The BPMN model instance to check for participants.
     * @param processDefinitionKey The process definition key to match against participant processes.
     * @return True if there is at least one multi-instance participant associated with the specified process definition key; false otherwise.
     */
    private boolean hasMultiInstanceParticipant(BpmnModelInstance modelInstance, String processDefinitionKey) {
        return modelInstance.getModelElementsByType(Participant.class).stream()
                .anyMatch(participant -> participant.getProcess() != null
                        && processDefinitionKey.equals(participant.getProcess().getId())
                        && participant.getParticipantMultiplicity() != null);
    }

    /**
     * Starts a single conditional process instance if there are no active instances of the given process definition.
     * @param definition The process definition to start an instance of.
     * @param startEvent The StartEvent that defines the guard condition for starting the process.
     * @param guardExpression The guard expression that must be satisfied to start the process.
     */
    private void startSingleConditionalProcessIfNeeded(ProcessDefinition definition,
                                                       StartEvent startEvent,
                                                       String guardExpression) {
        long activeInstances = runtimeService.createProcessInstanceQuery()
                .processDefinitionKey(definition.getKey())
                .active()
                .count();

        if (activeInstances == 0) {
            startConditionalProcess(definition, startEvent, guardExpression,
                    DEFAULT_CONDITIONAL_START_BUSINESS_KEY);
        }
    }

    private boolean isEmptyBreachedArtworksGuard(String guardExpression) {
        return guardExpression.trim().matches(
                "(?i)Breached\\s+Artworks\\.count\\s*>\\s*0"
        );
    }

    private String extractGuard(ExtensionElements extensionElements) {
        if (extensionElements == null || extensionElements.getDomElement() == null) {
            return null;
        }

        return extensionElements.getDomElement().getChildElements().stream()
                .filter(this::isSpaceGuard)
                .map(DomElement::getTextContent)
                .map(String::trim)
                .filter(text -> !text.isBlank())
                .findFirst()
                .orElse(null);
    }

    private boolean isSpaceGuard(DomElement domElement) {
        return GUARD_LOCAL_NAME.equalsIgnoreCase(domElement.getLocalName())
                && SPACE_NS.equals(domElement.getNamespaceURI());
    }

    private void startConditionalProcess(ProcessDefinition definition,
                                         StartEvent startEvent,
                                         String guardExpression,
                                         String businessKey) {
        try {
            var builder = runtimeService.createProcessInstanceById(definition.getId())
                    .startBeforeActivity(startEvent.getId())
                    .setVariable("__spaceConditionalStartEventId", startEvent.getId())
                    .setVariable("__spaceConditionalStartGuard", guardExpression);

            if (businessKey != null && !businessKey.isBlank()) {
                builder.businessKey(businessKey);
            }

            builder.execute();

            log.info("[EnvironmentConditionalStart] Triggered process '{}' from StartEvent '{}' with guard '{}'{}",
                    definition.getKey(),
                    startEvent.getId(),
                    guardExpression,
                    businessKey != null && !businessKey.isBlank() ? " | BK=" + businessKey : "");
        } catch (Exception e) {
            log.error("[EnvironmentConditionalStart] Failed to trigger process '{}' for StartEvent '{}': {}",
                    definition.getKey(), startEvent.getId(), e.getMessage(), e);
        }
    }

    private Set<String> findCollaborationBusinessKeys(BpmnModelInstance modelInstance) {
        Set<String> keys = new LinkedHashSet<>();
        if (modelInstance == null) {
            return keys;
        }

        for (Collaboration collaboration : modelInstance.getModelElementsByType(Collaboration.class)) {
            for (Participant participant : collaboration.getParticipants()) {
                Process participantProcess = participant.getProcess();
                if (participantProcess == null || participantProcess.getId() == null || participantProcess.getId().isBlank()) {
                    continue;
                }

                for (ProcessInstance instance : runtimeService.createProcessInstanceQuery()
                        .processDefinitionKey(participantProcess.getId())
                        .active()
                        .list()) {
                    String businessKey = instance.getBusinessKey();
                    if (businessKey != null && !businessKey.isBlank()) {
                        keys.add(businessKey);
                    }
                }
            }
        }

        return keys;
    }
}
