package org.unicam.intermediate.service.environmental;

import lombok.extern.slf4j.Slf4j;
import org.camunda.bpm.engine.RepositoryService;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.delegate.DelegateExecution;
import org.camunda.bpm.engine.repository.ProcessDefinition;
import org.camunda.bpm.engine.runtime.ProcessInstance;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.camunda.bpm.model.bpmn.instance.Collaboration;
import org.camunda.bpm.model.bpmn.instance.camunda.CamundaProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.unicam.intermediate.models.pojo.DevicePlacement;
import org.unicam.intermediate.models.pojo.EnvironmentData;
import org.unicam.intermediate.models.pojo.Participant;
import org.unicam.intermediate.models.pojo.PhysicalPlace;
import org.unicam.intermediate.service.participant.ParticipantDataService;

import java.util.*;

@Service
@Slf4j
public class DeviceInstanceService {
    // Constant for the process variable that indicates a fixed device instance
    public static final String FIXED_DEVICE_VARIABLE = "__spaceFixedDevice";

    private final RepositoryService repositoryService;
    private final RuntimeService runtimeService;
    private final EnvironmentDataService environmentDataService;
    private final ParticipantDataService participantDataService;

    /**
     * Creates a service for managing fixed device instances in the environment.
     */
    public DeviceInstanceService(RepositoryService repositoryService, RuntimeService runtimeService,
                                 EnvironmentDataService environmentDataService,
                                 ParticipantDataService participantDataService) {
        this.repositoryService = repositoryService;
        this.runtimeService = runtimeService;
        this.environmentDataService = environmentDataService;
        this.participantDataService = participantDataService;
    }

    private record DeviceTemplate(String collaborationId, String participantId, String name, String type,
                                  String definitionId) {}
    private record Device(DeviceTemplate template, String placeId) {}

    /**
     * Creates a device for each configured place in the deployment.
     * @param deploymentId the deployment containing the device processes
     * @throws IllegalStateException if the deployment has no device processes or fails to start them
     */
    @Transactional
    public synchronized void startForDeployment(String deploymentId) {
        EnvironmentData data = environmentDataService.getData();
        if (data == null) return;

        List<ProcessDefinition> definitions = repositoryService.createProcessDefinitionQuery()
                .deploymentId(deploymentId).list();
        if (definitions.isEmpty()) {
            if (data.getDevicePlacements() == null || data.getDevicePlacements().isEmpty()) {
                return;
            }
            throw new IllegalStateException("Device configuration has no process definitions in deployment " + deploymentId);
        }

        List<Device> devices = findDevices(data, definitions);
        for (Device device : devices) {
            startDevice(device);
        }

        log.info("[DeviceInstances] Started {} fixed device instances for deployment {}", devices.size(), deploymentId);
    }

    /**
     * Finds the device placements in the environment data and prepares a device for each physical place in the logical group.
     * @param data the environment data containing device placements
     * @param definitions the process definitions in the deployment
     * @return a list of devices to be started, each associated with a physical place
     * @throws IllegalArgumentException if any placement is invalid or duplicates are found
     */
    private List<Device> findDevices(EnvironmentData data, List<ProcessDefinition> definitions) {
        List<Device> devices = new ArrayList<>();
        Map<String, DeviceTemplate> templates = new HashMap<>();
        Set<String> seen = new HashSet<>();
        List<DevicePlacement> placements = data.getDevicePlacements() == null ? List.of() : data.getDevicePlacements();

        for (DevicePlacement placement : placements) {
            if (placement == null || placement.getParticipantId() == null || placement.getParticipantId().isBlank()
                    || placement.getLogicalPlace() == null || placement.getLogicalPlace().isBlank()) {
                throw new IllegalArgumentException("Each device placement requires participantId and logicalPlace");
            }

            String logicalId = environmentDataService.resolveLogicalPlaceId(placement.getLogicalPlace())
                    .orElseThrow(() -> new IllegalArgumentException("Unknown device logical place: " + placement.getLogicalPlace()));
            var template = findPlacementParticipant(placement.getParticipantId(), definitions);
            String processKey = template.getProcess().getId();
            ProcessDefinition processDefinition = definitions.stream()
                    .filter(definition -> processKey.equals(definition.getKey()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Missing executable process: " + processKey));
            DeviceTemplate deviceTemplate = templates.computeIfAbsent(processDefinition.getId(), this::readDeviceTemplate);
            if (!deviceTemplate.participantId().equals(template.getId())) {
                throw new IllegalArgumentException("Device participant does not match process: " + template.getId());
            }
            List<PhysicalPlace> places = environmentDataService.getPhysicalPlaces().stream()
                    .filter(place -> environmentDataService.isPhysicalPlaceInLogicalPlace(place.getId(), logicalId))
                    .toList();
            if (places.isEmpty()) {
                throw new IllegalArgumentException("Device logical place has no physical places: " + placement.getLogicalPlace());
            }
            for (PhysicalPlace place : places) {
                String key = deviceTemplate.collaborationId() + ":" + template.getId() + ":" + place.getId();
                if (!seen.add(key)) {
                    throw new IllegalArgumentException("Duplicate device placement: " + key);
                }
                devices.add(new Device(deviceTemplate, place.getId()));
            }
        }
        return devices;
    }

    /**
     * Finds the BPMN participant for a device placement, ensuring it exists and has multiplicity.
     * @param participantId the BPMN participant ID
     * @param definitions the process definitions in the deployment
     * @return the BPMN participant instance
     * @throws IllegalArgumentException if the participant does not exist or lacks multiplicity
     */
    private org.camunda.bpm.model.bpmn.instance.Participant findPlacementParticipant(
            String participantId, List<ProcessDefinition> definitions) {
        for (ProcessDefinition definition : definitions) {
            BpmnModelInstance model = repositoryService.getBpmnModelInstance(definition.getId());
            var candidate = model.getModelElementById(participantId);
            if (candidate instanceof org.camunda.bpm.model.bpmn.instance.Participant participant) {
                if (participant.getProcess() != null && participant.getParticipantMultiplicity() != null) {
                    return participant;
                }
                break;
            }
        }
        throw new IllegalArgumentException("Device participant must exist and have BPMN multiplicity: " + participantId);
    }

    /**
     * Registers the device and starts its process at the assigned place.
     * @param device the device to start
     * @throws IllegalStateException if the device process fails to start or register
     * @throws IllegalArgumentException if the device placement is invalid
     */
    private void startDevice(Device device) {
        try {
            ProcessInstance instance = runtimeService.startProcessInstanceById(device.template().definitionId(),
                    Map.of("placeId", device.placeId(), FIXED_DEVICE_VARIABLE, true));
            if (!isDeviceInstance(instance.getId(), instance.getBusinessKey())) {
                throw new IllegalStateException("Device process start listener did not register the participant");
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException("Failed to start device at " + device.placeId(), e);
        }
    }

    /**
     * Registers the device participant before its process reaches its first activity.
     * This method is called by the device process's start listener.
     * @param execution the execution of the device process
     * @throws IllegalArgumentException if the device placement is invalid
     * @throws IllegalStateException if the device process fails to register
     */
    public void initializeDevice(DelegateExecution execution) {
        Object place = execution.getVariable("placeId");
        if (place == null || isDeviceInstance(execution.getProcessInstanceId(), execution.getProcessBusinessKey())) {
            return;
        }
        Optional<DeviceTemplate> template = findDeviceTemplate(execution.getProcessDefinitionId());
        if (template.isEmpty()) {
            return;
        }
        if (!(place instanceof String placeId) || placeId.isBlank()
                || environmentDataService.getPhysicalPlace(placeId).isEmpty()) {
            throw new IllegalArgumentException("Device process has an invalid placeId: " + place);
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Device initialization requires an active transaction");
        }
        String id = execution.getProcessInstanceId();
        boolean positionFixed = Boolean.TRUE.equals(execution.getVariable(FIXED_DEVICE_VARIABLE));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    participantDataService.removeParticipant(id);
                }
            }
        });
        execution.setProcessBusinessKey(id);
        execution.setVariable("participantId", id);
        register(id, template.orElseThrow(), placeId, positionFixed);
    }

    public static boolean isDeviceInstance(String processId, String businessKey) {
        return processId != null && processId.equals(businessKey);
    }

    /**
     * Checks if a participant ID corresponds to a configured fixed device in the environment data.
     * @param participantId the participant ID to check
     * @return true if the participant is a configured fixed device, false otherwise
     */
    public boolean isConfiguredFixedParticipant(String participantId) {
        EnvironmentData data = environmentDataService.getData();
        return participantId != null && data != null && data.getDevicePlacements() != null
                && data.getDevicePlacements().stream()
                .filter(Objects::nonNull)
                .anyMatch(placement -> participantId.equals(placement.getParticipantId()));
    }

    /**
     * Returns a map of device participant IDs to their types (sensor or actuator) for all device processes in the repository.
     * @return a map of participant IDs to device types
     */
    public Map<String, String> getDeviceTypes() {
        Map<String, String> deviceTypes = new HashMap<>();
        List<ProcessDefinition> definitions = repositoryService.createProcessDefinitionQuery()
                .latestVersion()
                .active()
                .list();
        for (ProcessDefinition definition : definitions) {
            BpmnModelInstance model = repositoryService.getBpmnModelInstance(definition.getId());
            if (model == null) {
                continue;
            }
            for (var participant : model.getModelElementsByType(
                    org.camunda.bpm.model.bpmn.instance.Participant.class)) {
                String type = deviceType(participant);
                if (type != null) {
                    deviceTypes.putIfAbsent(participant.getId(), type);
                }
            }
        }
        return deviceTypes;
    }

    /**
     * Checks if a process instance is a configured fixed device instance at the given position.
     * @param instance the process instance to check
     * @param position the physical place ID to check against
     * @return true if the instance is a configured fixed device at the position, false otherwise
     */
    public boolean isConfiguredFixedInstance(ProcessInstance instance, String position) {
        if (instance == null || position == null || position.isBlank()) {
            return false;
        }

        // Check if the instance has the fixed device variable set to true
        if (Boolean.TRUE.equals(runtimeService.getVariable(instance.getId(), FIXED_DEVICE_VARIABLE))) {
            return true;
        }

        if (!isDeviceInstance(instance.getId(), instance.getBusinessKey())) {
            return false;
        }

        ProcessDefinition definition = repositoryService.getProcessDefinition(instance.getProcessDefinitionId());
        EnvironmentData data = environmentDataService.getData();
        if (definition == null || data == null || data.getDevicePlacements() == null) {
            return false;
        }

        BpmnModelInstance model = repositoryService.getBpmnModelInstance(instance.getProcessDefinitionId());
        if (model == null) return false;

        // Check if the participant ID of the instance matches any device placement in the environment data
        for (DevicePlacement placement : data.getDevicePlacements()) {
            if (placement == null || placement.getParticipantId() == null || placement.getParticipantId().isBlank()) {
                continue;
            }

            var candidate = model.getModelElementById(placement.getParticipantId());
            if (candidate instanceof org.camunda.bpm.model.bpmn.instance.Participant participant
                    && participant.getProcess() != null
                    && definition.getKey().equals(participant.getProcess().getId())
                    && environmentDataService.isPhysicalPlaceInLogicalPlace(position, placement.getLogicalPlace())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads the device process's participant and collaboration from BPMN.
     * @param definitionId the process definition ID
     * @return the device template, or empty if the process is not a device
     * @throws IllegalArgumentException if the process is a device but has invalid BPMN
     */
    private DeviceTemplate readDeviceTemplate(String definitionId) {
        return findDeviceTemplate(definitionId).orElseThrow(() ->
                new IllegalArgumentException("Device process must have a BPMN participant of type sensor or actuator: "
                        + definitionId));
    }

    /**
     * Finds the device template for a process definition, or returns empty if the process is not a device.
     * @param definitionId the process definition ID
     * @return an optional containing the device template, or empty if the process is not a device
     * @throws IllegalArgumentException if the process is a device but has invalid BPMN
     * @throws IllegalStateException if the process definition or BPMN model is missing
     */
    private Optional<DeviceTemplate> findDeviceTemplate(String definitionId) {
        ProcessDefinition definition = repositoryService.getProcessDefinition(definitionId);
        if (definition == null) {
            throw new IllegalStateException("Missing device process definition: " + definitionId);
        }

        BpmnModelInstance model = repositoryService.getBpmnModelInstance(definitionId);
        if (model == null) {
            throw new IllegalStateException("Missing BPMN model for device process: " + definitionId);
        }

        // Check if any participant in the BPMN model corresponds to this process definition and has a valid device type
        boolean device = model.getModelElementsByType(org.camunda.bpm.model.bpmn.instance.Participant.class).stream()
                .anyMatch(participant -> participant.getProcess() != null
                        && definition.getKey().equals(participant.getProcess().getId())
                        && deviceType(participant) != null);

        if (!device) return Optional.empty();

        DeviceTemplate result = null;

        // Iterate through collaborations and participants to find the matching participant for this device process
        for (Collaboration collaboration : model.getModelElementsByType(Collaboration.class)) {
            for (var participant : collaboration.getParticipants()) {
                if (participant.getProcess() == null || !definition.getKey().equals(participant.getProcess().getId())) {
                    continue;
                }

                if (result != null) {
                    throw new IllegalArgumentException("Device process must belong to one BPMN participant: "
                            + definition.getKey());
                }

                if (collaboration.getId() == null || collaboration.getId().isBlank()) {
                    throw new IllegalArgumentException("Device participant has no collaboration: " + participant.getId());
                }

                String name = participant.getName() == null || participant.getName().isBlank()
                        ? participant.getId() : participant.getName();
                String type = deviceType(participant);
                if (type == null) {
                    throw new IllegalArgumentException("Device process must have type sensor or actuator: "
                            + participant.getId());
                }

                result = new DeviceTemplate(collaboration.getId(), participant.getId(), name, type, definitionId);
            }
        }
        if (result == null) {
            throw new IllegalArgumentException("Device process has no BPMN participant: " + definition.getKey());
        }

        return Optional.of(result);
    }

    /**
     * Reads the device type (sensor or actuator) from the BPMN participant's Camunda properties.
     * The participant must have a Camunda property named "type" with value "sensor" or "actuator".
     * If the property is missing or has an invalid value, this method returns null.
     * @param participant the BPMN participant to inspect
     * @return the device type, or null if not found or invalid
     */
    private String deviceType(org.camunda.bpm.model.bpmn.instance.Participant participant) {
        var extensions = participant.getProcess().getExtensionElements();
        if (extensions != null) {
            for (CamundaProperties properties : extensions.getElementsQuery().filterByType(CamundaProperties.class).list()) {
                for (var property : properties.getCamundaProperties()) {
                    if ("type".equals(property.getCamundaName())
                            && ("sensor".equalsIgnoreCase(property.getCamundaValue())
                            || "actuator".equalsIgnoreCase(property.getCamundaValue()))) {
                        return property.getCamundaValue().toLowerCase();
                    }
                }
            }
        }
        return null;
    }

    /**
     * Registers a device participant with its fixed position in the environment.
     * @param id the participant ID (process instance ID)
     * @param template the device template containing the participant's name and type
     * @param place the physical place ID where the device is located
     */
    private void register(String id, DeviceTemplate template, String place, boolean positionFixed) {
        Participant participant = new Participant();
        participant.setId(id);
        participant.setName(template.name());
        participant.setPosition(place);
        participant.setPositionFixed(positionFixed);
        participant.getAttributes().put("type", template.type());
        participantDataService.addParticipant(participant);
    }
}
