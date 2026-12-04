package org.unicam.intermediate.service.task;

import lombok.RequiredArgsConstructor;
import org.camunda.bpm.engine.RepositoryService;
import org.camunda.bpm.engine.TaskService;
import org.camunda.bpm.engine.task.Task;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.camunda.bpm.model.bpmn.instance.UserTask;
import org.camunda.bpm.model.bpmn.instance.camunda.CamundaProperties;
import org.springframework.stereotype.Service;
import org.unicam.intermediate.models.pojo.PhysicalPlace;
import org.unicam.intermediate.service.environmental.EnvironmentDataService;
import org.unicam.intermediate.service.participant.ParticipantService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Service for handling participant confirmations in the Camunda BPM engine.
 */
@Service
@RequiredArgsConstructor
public class ParticipantConfirmationService {
    private final TaskService taskService;
    private final RepositoryService repositoryService;
    private final ParticipantService participantService;
    private final EnvironmentDataService environmentDataService;

    /**
     * Retrieves a list of pending confirmation tasks for a given participant.
     * @param participantId The ID of the participant for whom to retrieve pending confirmation tasks.
     * @return A list of maps containing task details, including task ID, activity ID, message, and type.
     */
    public List<Map<String, Object>> pending(String participantId) {
        return taskService.createTaskQuery().active().list().stream()
                .filter(task -> belongsToParticipant(task, participantId) && isMobileConfirmation(task))
                .map(task -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("id", task.getId());
                    result.put("activityId", task.getTaskDefinitionKey());
                    result.put("message", task.getName() == null || task.getName().isBlank()
                            ? task.getTaskDefinitionKey() : task.getName());
                    result.put("type", "confirmation");
                    Map<String, String> properties = properties(task);
                    if (properties.containsKey("mobileSelectionVariable")) {
                        result.put("selectionOptions", selectionOptions(properties));
                    }
                    return result;
                })
                .toList();
    }

    /**
     * Completes a confirmation task for a given participant and task ID.
     * @param participantId The ID of the participant attempting to complete the task.
     * @param taskId The ID of the task to be completed.
     * @return True if the task was successfully completed; false otherwise (e.g., if the task does not exist, does not belong to the participant, or is not a mobile confirmation task).
     */
    public boolean complete(String participantId, String taskId, String selectedValue) {
        Task task = taskService.createTaskQuery().taskId(taskId).active().singleResult();
        if (task == null || !belongsToParticipant(task, participantId) || !isMobileConfirmation(task)) {
            return false;
        }
        Map<String, String> properties = properties(task);
        String variable = properties.get("mobileSelectionVariable");
        if (variable == null) {
            taskService.complete(taskId);
        } else {
            boolean valid = selectedValue != null && selectionOptions(properties).stream()
                    .anyMatch(option -> selectedValue.equals(option.get("value")));
            if (!valid) {
                throw new IllegalArgumentException("The selected place is no longer available");
            }
            taskService.complete(taskId, Map.of(variable, selectedValue));
        }
        return true;
    }

    private List<Map<String, String>> selectionOptions(Map<String, String> properties) {
        String collection = properties.get("mobileSelectionCollection");
        String relation = properties.get("mobileSelectionRelation");
        String filter = properties.get("mobileSelectionFilter");
        if (collection == null || relation == null || filter == null) {
            throw new IllegalStateException("Incomplete mobile selection configuration");
        }
        String collectionId = environmentDataService.resolveLogicalPlaceId(collection)
                .orElseThrow(() -> new IllegalStateException("Unknown selection collection: " + collection));
        String filterId = environmentDataService.resolveLogicalPlaceId(filter)
                .orElseThrow(() -> new IllegalStateException("Unknown selection filter: " + filter));
        List<PhysicalPlace> places = environmentDataService.getPhysicalPlaces();
        Map<String, Map<String, String>> options = new LinkedHashMap<>();
        for (PhysicalPlace place : places) {
            if (place.getAttributes() == null
                    || !environmentDataService.isPhysicalPlaceInLogicalPlace(place.getId(), collectionId)) {
                continue;
            }
            Object reference = place.getAttributes().get(relation);
            if (!(reference instanceof String roomReference)) {
                continue;
            }
            String relatedId = environmentDataService.resolveLogicalPlaceId(roomReference).orElse(null);
            if (relatedId == null) {
                throw new IllegalStateException("Unknown selection relation: " + roomReference);
            }
            boolean hasMatch = places.stream().anyMatch(candidate ->
                    environmentDataService.isPhysicalPlaceInLogicalPlace(candidate.getId(), relatedId)
                            && environmentDataService.isPhysicalPlaceInLogicalPlace(candidate.getId(), filterId));
            if (hasMatch) {
                options.putIfAbsent(relatedId, Map.of("value", place.getId(), "label", roomReference));
            }
        }
        return new ArrayList<>(options.values());
    }

    private Map<String, String> properties(Task task) {
        BpmnModelInstance model = repositoryService.getBpmnModelInstance(task.getProcessDefinitionId());
        if (model == null || !(model.getModelElementById(task.getTaskDefinitionKey()) instanceof UserTask userTask)
                || userTask.getExtensionElements() == null) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        userTask.getExtensionElements().getElementsQuery().filterByType(CamundaProperties.class).list().stream()
                .flatMap(properties -> properties.getCamundaProperties().stream())
                .forEach(property -> result.put(property.getCamundaName(), property.getCamundaValue()));
        return result;
    }

    /**
     * Checks if a given task is a mobile confirmation task based on its BPMN model and extension elements.
     * @param task The task to check.
     * @return True if the task is a mobile confirmation task; false otherwise.
     */
    public boolean isMobileConfirmation(Task task) {
        return "true".equalsIgnoreCase(properties(task).get("mobileConfirmation"));
    }

    /**
     * Checks if a given task belongs to a specific participant.
     * @param task The task to check.
     * @param participantId The ID of the participant to check against.
     * @return True if the task belongs to the participant; false otherwise.
     */
    private boolean belongsToParticipant(Task task, String participantId) {
        return Objects.equals(participantId, participantService.resolveParticipantForTask(task));
    }
}
