package org.unicam.intermediate.service;

import lombok.extern.slf4j.Slf4j;
import org.camunda.bpm.engine.OptimisticLockingException;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.RepositoryService;
import org.camunda.bpm.engine.runtime.ProcessInstance;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.camunda.bpm.model.bpmn.instance.Collaboration;
import org.camunda.bpm.model.bpmn.instance.ConditionalEventDefinition;
import org.camunda.bpm.model.bpmn.instance.IntermediateCatchEvent;
import org.camunda.bpm.model.bpmn.instance.Participant;
import org.camunda.bpm.model.bpmn.instance.Process;
import org.camunda.bpm.model.xml.instance.ModelElementInstance;
import org.springframework.stereotype.Service;
import org.springframework.context.event.EventListener;
import org.unicam.intermediate.events.ParticipantPositionChangedEvent;
import org.unicam.intermediate.service.environmental.DeviceInstanceService;
import org.unicam.intermediate.service.environmental.ExternalAttributeRefreshService;
import org.unicam.intermediate.service.participant.ParticipantDataService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Slf4j
public class EnvironmentChangeNotifier {

    private static final String PARTICIPANT_ID_VARIABLE = "participantId";
    private static final String ENVIRONMENT_REVISION_VARIABLE = "__spaceEnvironmentRevision";
    private static final Pattern LOCAL_CONDITION = Pattern.compile(
            "^myPlace\\(\\)\\.([A-Za-z0-9_-]+)\\s*(?:==|!=|>=|<=|>|<)\\s*"
                    + "(?:'[^']*'|\"[^\"]*\"|true|false|null|-?\\d+(?:\\.\\d+)?)$",
            Pattern.CASE_INSENSITIVE);

    private final RuntimeService runtimeService;
    private final RepositoryService repositoryService;
    private final ParticipantDataService participantDataService;
    private final ExternalAttributeRefreshService externalAttributeRefreshService;

    public EnvironmentChangeNotifier(RuntimeService runtimeService,
                                     RepositoryService repositoryService,
                                     ParticipantDataService participantDataService,
                                     ExternalAttributeRefreshService externalAttributeRefreshService) {
        this.runtimeService = runtimeService;
        this.repositoryService = repositoryService;
        this.participantDataService = participantDataService;
        this.externalAttributeRefreshService = externalAttributeRefreshService;
    }

    @EventListener
    public void onParticipantPositionChanged(ParticipantPositionChangedEvent event) {
        if (event == null
                || event.participantId() == null
                || event.participantId().isBlank()
                || java.util.Objects.equals(event.oldPosition(), event.newPosition())) {
            return;
        }

        Set<String> places = new HashSet<>();
        if (event.oldPosition() != null && !event.oldPosition().isBlank()) {
            places.add(event.oldPosition());
        }
        if (event.newPosition() != null && !event.newPosition().isBlank()) {
            places.add(event.newPosition());
        }
        notifyAffectedProcessInstances(places, event.participantId());
    }

    public synchronized void notifyAllActiveProcessInstances() {
        notifyAffectedProcessInstances(null, null);
    }

    public synchronized void notifyPlacesChanged(Set<String> placeIds) {
        notifyAffectedProcessInstances(placeIds, null);
    }

    private synchronized void notifyAffectedProcessInstances(Set<String> placeIds, String movedParticipantId) {
        List<ProcessInstance> activeInstances = runtimeService.createProcessInstanceQuery()
                .active()
                .list();
        Map<String, Boolean> localConditionsByDefinition = new HashMap<>();
        int notified = 0;

        for (ProcessInstance instance : activeInstances) {
            if (placeIds != null && !placeIds.isEmpty()
                    && DeviceInstanceService.isDeviceInstance(instance.getId(), instance.getBusinessKey())
                    && !instance.getId().equals(movedParticipantId)
                    && localConditionsByDefinition.computeIfAbsent(instance.getProcessDefinitionId(),
                            this::hasOnlyLocalConditions)) {
                var position = participantDataService.getParticipant(instance.getId())
                        .map(org.unicam.intermediate.models.pojo.Participant::getPosition)
                        .filter(value -> !value.isBlank());
                if (position.isPresent() && !placeIds.contains(position.get())) {
                    continue;
                }
            }
            try {
                notifyProcessInstanceEnvironmentChanged(instance);
                notified++;
            } catch (OptimisticLockingException e) {
                log.debug("[EnvironmentChangeNotifier] Skipped concurrent update for process instance {}",
                        instance.getId());
            }
        }

        log.debug("[EnvironmentChangeNotifier] Environment change propagated | notified={} | activeProcessInstances={}",
                notified, activeInstances.size());
    }

    private boolean hasOnlyLocalConditions(String definitionId) {
        var definition = repositoryService.getProcessDefinition(definitionId);
        BpmnModelInstance model = repositoryService.getBpmnModelInstance(definitionId);
        if (definition == null || model == null) {
            return false;
        }

        boolean foundCondition = false;
        for (ConditionalEventDefinition event : model.getModelElementsByType(ConditionalEventDefinition.class)) {
            ModelElementInstance parent = event.getParentElement();
            ModelElementInstance ancestor = parent;
            while (ancestor != null && !(ancestor instanceof Process)) {
                ancestor = ancestor.getParentElement();
            }
            if (!(ancestor instanceof Process process) || !definition.getKey().equals(process.getId())) {
                continue;
            }
            if (!(parent instanceof IntermediateCatchEvent) || event.getCondition() == null) {
                return false;
            }
            String expression = event.getCondition().getTextContent();
            if (expression == null) {
                return false;
            }
            expression = expression.trim();
            if (expression.startsWith("${") && expression.endsWith("}")) {
                expression = expression.substring(2, expression.length() - 1).trim();
            }
            Matcher matcher = LOCAL_CONDITION.matcher(expression);
            if (!matcher.matches()) {
                return false;
            }
            foundCondition = true;
        }
        return foundCondition;
    }

    public synchronized void notifyProcessInstanceChanged(String processInstanceId, String participantId) {
        if (processInstanceId == null || processInstanceId.isBlank()) {
            return;
        }

        ProcessInstance source = runtimeService.createProcessInstanceQuery()
                .processInstanceId(processInstanceId)
                .singleResult();
        if (source == null) {
            log.warn("[EnvironmentChangeNotifier] Process instance {} not found", processInstanceId);
            return;
        }

        List<String> processInstanceIds = findRelatedProcessInstances(source);
        for (String relatedProcessInstanceId : processInstanceIds) {
            ProcessInstance related = runtimeService.createProcessInstanceQuery()
                    .processInstanceId(relatedProcessInstanceId)
                    .singleResult();
            if (related == null) {
                continue;
            }

            try {
                notifyProcessInstanceEnvironmentChanged(related);
            } catch (OptimisticLockingException e) {
                log.debug("[EnvironmentChangeNotifier] Skipped concurrent update for related process instance {}",
                        related.getId());
            }
        }

        log.info("[EnvironmentChangeNotifier] Published environment change | processInstances={} | participantId={} | businessKey={}",
                processInstanceIds.size(), participantId, source.getBusinessKey());
    }

    /** Updates the process without replacing a device's identity. */
    private void notifyProcessInstanceEnvironmentChanged(ProcessInstance instance) {
        if (instance == null) {
            return;
        }

        Map<String, Object> variables = new java.util.HashMap<>();
        variables.put(ENVIRONMENT_REVISION_VARIABLE, System.nanoTime());

        if (!DeviceInstanceService.isDeviceInstance(instance.getId(), instance.getBusinessKey())) {
            String mappedParticipantId = resolveParticipantId(instance, instance);
            if (mappedParticipantId != null) {
                variables.put(PARTICIPANT_ID_VARIABLE, mappedParticipantId);
            }
        }

        runtimeService.setVariables(instance.getId(), variables);
    }

    private List<String> findRelatedProcessInstances(ProcessInstance source) {
        Set<String> ids = new HashSet<>();
        ids.add(source.getId());

        if (source.getBusinessKey() != null && !source.getBusinessKey().isBlank()) {
            runtimeService.createProcessInstanceQuery()
                    .processInstanceBusinessKey(source.getBusinessKey())
                    .active()
                    .list()
                    .forEach(instance -> ids.add(instance.getId()));
        }

        BpmnModelInstance model = repositoryService.getBpmnModelInstance(source.getProcessDefinitionId());
        if (model == null) {
            return new ArrayList<>(ids);
        }

        for (Collaboration collaboration : model.getModelElementsByType(Collaboration.class)) {
            for (Participant participant : collaboration.getParticipants()) {
                Process process = participant.getProcess();
                if (process == null || process.getId() == null) {
                    continue;
                }
                runtimeService.createProcessInstanceQuery()
                        .processDefinitionKey(process.getId())
                        .active()
                        .list()
                        .forEach(instance -> ids.add(instance.getId()));
            }
        }

        return new ArrayList<>(ids);
    }

    private String resolveParticipantId(ProcessInstance source, ProcessInstance related) {
        BpmnModelInstance model = repositoryService.getBpmnModelInstance(source.getProcessDefinitionId());
        if (model == null) {
            return null;
        }

        String relatedProcessKey = repositoryService
                .getProcessDefinition(related.getProcessDefinitionId())
                .getKey();
        for (Collaboration collaboration : model.getModelElementsByType(Collaboration.class)) {
            for (Participant participant : collaboration.getParticipants()) {
                Process process = participant.getProcess();
                if (process != null
                        && process.getId().equals(relatedProcessKey)) {
                    return participant.getId();
                }
            }
        }
        return null;
    }
}
