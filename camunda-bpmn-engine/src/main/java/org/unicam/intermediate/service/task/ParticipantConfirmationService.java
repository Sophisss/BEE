package org.unicam.intermediate.service.task;

import lombok.RequiredArgsConstructor;
import org.camunda.bpm.engine.RepositoryService;
import org.camunda.bpm.engine.TaskService;
import org.camunda.bpm.engine.task.Task;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.camunda.bpm.model.bpmn.instance.ExtensionElements;
import org.camunda.bpm.model.bpmn.instance.UserTask;
import org.camunda.bpm.model.bpmn.instance.camunda.CamundaProperties;
import org.springframework.stereotype.Service;
import org.unicam.intermediate.service.participant.ParticipantService;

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

    /**
     * Retrieves a list of pending confirmation tasks for a given participant.
     * @param participantId The ID of the participant for whom to retrieve pending confirmation tasks.
     * @return A list of maps containing task details, including task ID, activity ID, message, and type.
     */
    public List<Map<String, String>> pending(String participantId) {
        return taskService.createTaskQuery().active().list().stream()
                .filter(task -> belongsToParticipant(task, participantId) && isMobileConfirmation(task))
                .map(task -> Map.of(
                        "id", task.getId(),
                        "activityId", task.getTaskDefinitionKey(),
                        "message", task.getName() == null || task.getName().isBlank()
                                ? task.getTaskDefinitionKey() : task.getName(),
                        "type", "confirmation"))
                .toList();
    }

    /**
     * Completes a confirmation task for a given participant and task ID.
     * @param participantId The ID of the participant attempting to complete the task.
     * @param taskId The ID of the task to be completed.
     * @return True if the task was successfully completed; false otherwise (e.g., if the task does not exist, does not belong to the participant, or is not a mobile confirmation task).
     */
    public boolean complete(String participantId, String taskId) {
        Task task = taskService.createTaskQuery().taskId(taskId).active().singleResult();
        if (task == null || !belongsToParticipant(task, participantId) || !isMobileConfirmation(task)) {
            return false;
        }
        taskService.complete(taskId);
        return true;
    }

    /**
     * Checks if a given task is a mobile confirmation task based on its BPMN model and extension elements.
     * @param task The task to check.
     * @return True if the task is a mobile confirmation task; false otherwise.
     */
    public boolean isMobileConfirmation(Task task) {
        BpmnModelInstance model = repositoryService.getBpmnModelInstance(task.getProcessDefinitionId());
        if (model == null || !(model.getModelElementById(task.getTaskDefinitionKey()) instanceof UserTask userTask)) {
            return false;
        }
        ExtensionElements extensions = userTask.getExtensionElements();
        if (extensions == null) return false;
        return extensions.getElementsQuery().filterByType(CamundaProperties.class).list().stream()
                .flatMap(properties -> properties.getCamundaProperties().stream())
                .anyMatch(property -> "mobileConfirmation".equals(property.getCamundaName())
                        && "true".equalsIgnoreCase(property.getCamundaValue()));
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
