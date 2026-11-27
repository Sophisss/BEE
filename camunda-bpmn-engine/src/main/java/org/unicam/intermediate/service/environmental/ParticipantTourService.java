package org.unicam.intermediate.service.environmental;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.TaskService;
import org.camunda.bpm.engine.runtime.ProcessInstance;
import org.springframework.stereotype.Service;
import org.unicam.intermediate.models.dto.TourResponse;
import org.unicam.intermediate.models.pojo.Edge;
import org.unicam.intermediate.models.pojo.Participant;
import org.unicam.intermediate.models.pojo.PhysicalPlace;
import org.unicam.intermediate.service.ProcessVariableService;
import org.unicam.intermediate.service.environmental.binding.BindingTaskRegistry;
import org.unicam.intermediate.service.environmental.movement.MovementTaskRegistry;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Service responsible for calculating optimal spatial navigation tours and target physical places
 * for process participants based on preferences and accessibility constraints.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ParticipantTourService {

    private final EnvironmentDataService environmentDataService;
    private final MovementTaskRegistry movementTaskRegistry;
    private final ProcessVariableService processVariableService;
    private final RuntimeService runtimeService;
    private final BoundParticipantsDiscordanceMonitor boundParticipantsMonitor;
    private final TaskService taskService;
    private final BindingTaskRegistry bindingTaskRegistry;

    /**
     * In-memory registry to track visited physical places per participant.
     * Prevents previously visited POIs from reappearing in calculated navigation paths.
     */
    private final Map<String, Set<String>> visitedPlacesMap = new ConcurrentHashMap<>();

    /**
     * Internal record to hold both the full navigation path and the dynamically ordered target POI IDs.
     */
    private record TourPathResult(List<String> orderedTargetIds, List<String> navigationPath) {
    }

    /**
     * Calculates and synchronizes recalculated target places directly into Camunda process variables
     * and updates the active movement pending action in MovementTaskRegistry.
     *
     * @param participant       the participant entity
     * @param processInstanceId active process instance ID
     * @return recalculated {@link TourResponse}
     */
    public TourResponse calculateAndSyncTour(Participant participant, String processInstanceId) {
        TourResponse response = calculateTour(participant);

        if (processInstanceId != null && response != null) {
            List<String> orderedTargets = response.getTargetPlaceIds() != null
                    ? response.getTargetPlaceIds()
                    : List.of();
            List<String> navigationPath = response.getNavigationPath() != null
                    ? response.getNavigationPath()
                    : List.of();

            try {
                syncProcessVariables(processInstanceId, orderedTargets, navigationPath);

                if (!orderedTargets.isEmpty()) {
                    String nextDestination = orderedTargets.get(0);
                    movementTaskRegistry.updateDestinationFromTour(participant.getId(), nextDestination);
                    for (String partnerId : boundParticipantsMonitor.getBoundPartners(participant.getId())) {
                        movementTaskRegistry.updateDestinationFromTour(partnerId, nextDestination);
                        String partnerProcessInstanceId = findProcessInstanceIdForParticipant(partnerId);
                        if (partnerProcessInstanceId != null) {
                            syncProcessVariables(partnerProcessInstanceId, orderedTargets, navigationPath);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[TOUR_SERVICE] Could not sync targetPlaceIds/navigationPath to process instance: {}", e.getMessage());
            }
        }

        return response;
    }

    /**
     * Synchronizes tour target places and navigation path in a fully generic way.
     * Dynamically inspects all process variables (top-level or nested Maps) and updates
     * any field matching target place IDs or navigation paths without relying on hardcoded variable names.
     *
     * @param processInstanceId active process instance ID
     * @param targetPlaceIds    calculated target place IDs
     * @param navigationPath    calculated navigation path
     */
    public void syncProcessVariables(String processInstanceId, List<String> targetPlaceIds, List<String> navigationPath) {
        if (processInstanceId == null || processInstanceId.isBlank()) {
            return;
        }

        try {
            Map<String, Object> variables = runtimeService.getVariables(processInstanceId);
            if (variables == null || variables.isEmpty()) {
                return;
            }

            for (Map.Entry<String, Object> entry : variables.entrySet()) {
                String varName = entry.getKey();
                Object varValue = entry.getValue();

                if (varValue instanceof Map<?, ?> nestedMap) {
                    String existingTargetKey = findMatchingKey(nestedMap.keySet(), this::isTargetPlacesKey);
                    String existingPathKey = findMatchingKey(nestedMap.keySet(), this::isNavigationPathKey);

                    boolean isTourContainer = isTourContainerKey(varName)
                            || existingTargetKey != null
                            || existingPathKey != null;

                    if (isTourContainer) {
                        String keyForTargets = (existingTargetKey != null) ? existingTargetKey : "targetPlaceIds";
                        String keyForPath = (existingPathKey != null) ? existingPathKey : "navigationPath";

                        processVariableService.setNestedField(processInstanceId, varName, keyForTargets, targetPlaceIds);
                        processVariableService.setNestedField(processInstanceId, varName, keyForPath, navigationPath);
                    }
                } else {
                    if (isTargetPlacesKey(varName)) {
                        processVariableService.setVariable(processInstanceId, varName, targetPlaceIds);
                    } else if (isNavigationPathKey(varName)) {
                        processVariableService.setVariable(processInstanceId, varName, navigationPath);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[TOUR_SERVICE] Failed to dynamically sync process variables for instance {}: {}",
                    processInstanceId, e.getMessage());
        }
    }

    private String findMatchingKey(Set<?> keys, java.util.function.Predicate<String> predicate) {
        for (Object keyObj : keys) {
            if (keyObj instanceof String keyStr && predicate.test(keyStr)) {
                return keyStr;
            }
        }
        return null;
    }

    private boolean isTourContainerKey(String varName) {
        if (varName == null || varName.isBlank()) return false;
        String normalized = varName.toLowerCase();
        return normalized.contains("tour") || normalized.contains("route")
                || normalized.contains("path") || normalized.contains("navigation");
    }

    /**
     * Determines if a given key name corresponds to target place IDs or related fields.
     * @param key the variable name to evaluate
     * @return true if the key is recognized as a target place identifier, false otherwise
     */
    private boolean isTargetPlacesKey(String key) {
        if (key == null || key.isBlank()) return false;
        String normalized = key.toLowerCase().replaceAll("[_-]", "");
        return normalized.equals("targetplaceids") || normalized.equals("targetplaces")
                || normalized.equals("targetplaceid") || normalized.equals("targetids")
                || normalized.equals("destinations") || normalized.equals("targets");
    }

    /**
     * Determines if a given key name corresponds to navigation path or related fields.
     * @param key the variable name to evaluate
     * @return true if the key is recognized as a navigation path identifier, false otherwise
     */
    private boolean isNavigationPathKey(String key) {
        if (key == null || key.isBlank()) return false;
        String normalized = key.toLowerCase().replaceAll("[_-]", "");
        return normalized.equals("navigationpath") || normalized.equals("path")
                || normalized.equals("waypoints") || normalized.equals("route")
                || normalized.equals("navigation");
    }

    /**
     * Finds the active process instance ID associated with a given participant ID.
     * It checks for process variables, business keys, and binding task executions to resolve the instance
     * @param participantId the participant identifier to search for
     * @return the process instance ID if found, or null if not found
     */
    private String findProcessInstanceIdForParticipant(String participantId) {
        if (participantId == null || participantId.isBlank()) {
            return null;
        }

        String instanceId = runtimeService.createProcessInstanceQuery()
                .active()
                .variableValueEquals("participantId", participantId)
                .list()
                .stream()
                .findFirst()
                .map(ProcessInstance::getProcessInstanceId)
                .orElse(null);

        if (instanceId != null) {
            return instanceId;
        }

        instanceId = runtimeService.createProcessInstanceQuery()
                .active()
                .processInstanceBusinessKey(participantId)
                .list()
                .stream()
                .findFirst()
                .map(ProcessInstance::getProcessInstanceId)
                .orElse(null);

        if (instanceId != null) {
            return instanceId;
        }

        instanceId = bindingTaskRegistry.findProcessInstanceIdForParticipant(participantId);
        if (instanceId != null) {
            log.info("[TOUR_SERVICE] Resolved process instance {} for participant {} from binding task execution",
                    instanceId, participantId);
            return instanceId;
        }

        org.camunda.bpm.engine.task.Task activeTask = taskService.createTaskQuery()
                .taskAssignee(participantId)
                .active()
                .singleResult();

        if (activeTask == null) {
            List<org.camunda.bpm.engine.task.Task> tasksWithVar = taskService.createTaskQuery()
                    .processVariableValueEquals("participantId", participantId)
                    .active()
                    .list();
            if (!tasksWithVar.isEmpty()) {
                activeTask = tasksWithVar.get(0);
            }
        }

        return activeTask != null ? activeTask.getProcessInstanceId() : null;
    }

    /**
     * Calculates target places and shortest navigation path dynamically based on participant attributes,
     * accessibility restrictions, and previously visited nodes.
     *
     * @param participant the participant requesting path calculation
     * @return calculated {@link TourResponse}
     */
    public TourResponse calculateTour(Participant participant) {
        if (participant == null) {
            return emptyTour();
        }

        List<PhysicalPlace> places = environmentDataService.getPhysicalPlaces();
        List<Edge> edges = environmentDataService.getEdges();

        // Safely retrieve participant identifier and position
        String currentPlaceId = participant.getPosition();
        String participantId = participant.getId();

        if (places == null || places.isEmpty()) {
            places = List.of();
        }

        if (edges == null || edges.isEmpty()) {
            edges = List.of();
        }

        // Register current position as visited if both ID and position are present
        if (participantId != null && !participantId.isBlank() && currentPlaceId != null && !currentPlaceId.isBlank()) {
            visitedPlacesMap
                    .computeIfAbsent(participantId, k -> new HashSet<>())
                    .add(currentPlaceId);
        }

        Set<String> visitedPlaces = (participantId != null)
                ? visitedPlacesMap.getOrDefault(participantId, Set.of())
                : Set.of();

        Map<String, Object> participantAttrs = (participant.getAttributes() != null)
                ? participant.getAttributes()
                : Map.of();

        // Flexible preferences extraction across multiple fallback keys
        List<String> participantPreferences = extractStringList(
                participantAttrs,
                "choices", "preferences", "interests", "tags", "attributes", "categories"
        );
        List<List<String>> preferenceGroups = extractPreferenceGroups(
                participantAttrs,
                "choices", "preferences", "interests", "tags", "attributes", "categories"
        );

        boolean needsAccessibility = isAccessibilityRequired(participantAttrs);
        Map<String, Set<String>> preferenceDomains = buildPreferenceDomains(places);

        List<PhysicalPlace> targetPlaces = places.stream()
                .filter(place -> !isInaccessible(place))
                .filter(place -> preferenceGroups.isEmpty()
                        ? matchesParticipantPreferences(place, participantPreferences, preferenceDomains)
                        : matchesPreferenceGroups(place, preferenceGroups))
                .toList();

        List<String> targetPlaceIds = targetPlaces.stream()
                .map(PhysicalPlace::getId)
                .filter(id -> id != null && !id.isBlank())
                .filter(id -> !visitedPlaces.contains(id))
                .collect(Collectors.toList());

        // If initial position is missing, return sorted target place IDs with an empty navigation path
        if (currentPlaceId == null || currentPlaceId.isBlank()) {
            targetPlaceIds.sort(String::compareTo);
            return new TourResponse(targetPlaceIds, List.of());
        }

        if (targetPlaceIds.isEmpty()) {
            return emptyTour();
        }

        // Build the environment graph
        Map<String, Set<String>> adjacency = buildAdjacency(places, edges, needsAccessibility);

        // Calculate the navigation path and dynamically order the target places according to the shortest reachable path.
        TourPathResult tourPathResult = buildNavigationPathAndOrder(currentPlaceId, targetPlaceIds, adjacency);

        return new TourResponse(tourPathResult.orderedTargetIds(), tourPathResult.navigationPath());
    }

    /**
     * Recalculates the route when a location is closed or changed in the environment.
     *
     * @param participant   the participant to re-route
     * @param closedPlaceId the ID of the location that became inaccessible
     * @return new {@link TourResponse} excluding the blocked node from the graph and destinations
     */
    public TourResponse handleEnvironmentalChange(Participant participant, String closedPlaceId) {
        log.info("[ParticipantTourService] Recalculating route for participant {} due to closure of location: {}",
                participant != null ? participant.getId() : "unknown", closedPlaceId);

        return calculateTour(participant);
    }

    /**
     * Checks if a physical place matches the participant's preferences based on attribute values and preference domains.
     * @param place the physical place to evaluate
     * @param participantPreferences the list of participant's preference strings
     * @param preferenceDomains the mapping of attribute keys to their possible values for preference matching
     * @return true if the place matches the participant's preferences, false otherwise
     */
    private boolean matchesParticipantPreferences(PhysicalPlace place,
                                                  List<String> participantPreferences,
                                                  Map<String, Set<String>> preferenceDomains) {
        if (place == null || participantPreferences.isEmpty()) {
            return false;
        }

        Map<String, Object> attributes = place.getAttributes();
        if (attributes == null || attributes.isEmpty()) {
            return false;
        }

        Set<String> requiredPreferences = participantPreferences.stream()
                .filter(pref -> pref != null && !pref.isBlank())
                .map(String::trim)
                .map(String::toLowerCase)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        if (requiredPreferences.isEmpty()) {
            return false;
        }

        Map<String, Set<String>> valuesByAttribute = new LinkedHashMap<>();
        attributes.forEach((key, value) -> {
            if (key == null || value == null) {
                return;
            }

            Set<String> normalizedValues = toStringList(value).stream()
                    .map(String::trim)
                    .map(String::toLowerCase)
                    .filter(item -> !item.isBlank())
                    .collect(Collectors.toSet());
            if (!normalizedValues.isEmpty()) {
                valuesByAttribute.put(key, normalizedValues);
            }
        });

        if (valuesByAttribute.isEmpty()) {
            return false;
        }

        Set<String> preferenceAttributes = preferenceDomains.entrySet().stream()
                .filter(entry -> entry.getValue().stream().anyMatch(requiredPreferences::contains))
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());

        // Preferences matching one attribute are OR; different attributes are AND.
        return !preferenceAttributes.isEmpty()
                && preferenceAttributes.stream()
                .allMatch(attribute -> {
                    Set<String> placeValues = valuesByAttribute.get(attribute);
                    return placeValues != null
                            && placeValues.stream().anyMatch(requiredPreferences::contains);
                });
    }

    /**
     * Matches explicit preference groups: all values inside one group are required,
     * while any group can match. This preserves the legacy flat-list behavior.
     */
    private boolean matchesPreferenceGroups(PhysicalPlace place, List<List<String>> preferenceGroups) {
        if (place == null || preferenceGroups == null || preferenceGroups.isEmpty()
                || place.getAttributes() == null || place.getAttributes().isEmpty()) {
            return false;
        }

        // Normalize place attribute values for comparison
        Set<String> placeValues = place.getAttributes().values().stream()
                .filter(Objects::nonNull)
                .flatMap(value -> toStringList(value).stream())
                .map(String::trim)
                .map(String::toLowerCase)
                .filter(value -> !value.isBlank())
                .collect(Collectors.toSet());

        return preferenceGroups.stream()
                .filter(group -> group != null && !group.isEmpty())
                .anyMatch(group -> group.stream()
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .map(String::toLowerCase)
                        .filter(value -> !value.isBlank())
                        .allMatch(placeValues::contains));
    }

    /**
     * Builds a mapping of attribute keys to their possible values across all physical places.
     * This is used to determine which attributes are relevant for participant preferences.
     * @param places list of available physical places
     * @return mapping of attribute keys to sets of normalized values
     */
    private Map<String, Set<String>> buildPreferenceDomains(List<PhysicalPlace> places) {
        Map<String, Set<String>> domains = new LinkedHashMap<>();
        for (PhysicalPlace place : places) {
            if (place == null || place.getAttributes() == null) {
                continue;
            }

            place.getAttributes().forEach((key, value) -> {
                if (key == null || value == null) {
                    return;
                }

                Set<String> normalizedValues = toStringList(value).stream()
                        .map(String::trim)
                        .map(String::toLowerCase)
                        .filter(item -> !item.isBlank())
                        .collect(Collectors.toSet());
                if (!normalizedValues.isEmpty()) {
                    domains.computeIfAbsent(key, ignored -> new HashSet<>()).addAll(normalizedValues);
                }
            });
        }
        return domains;
    }

    /**
     * Builds undirected graph adjacency list considering accessibility barriers if required.
     *
     * @param places             list of available physical places
     * @param edges              list of environmental edges/connections
     * @param needsAccessibility flag indicating whether accessible paths are strictly required
     * @return graph representation as an adjacency map
     */
    private Map<String, Set<String>> buildAdjacency(List<PhysicalPlace> places, List<Edge> edges, boolean needsAccessibility) {
        if (places == null) places = List.of();
        if (edges == null) edges = List.of();

        List<PhysicalPlace> finalPlaces = places;
        Set<String> physicalPlaceIds = places.stream()
                .filter(Objects::nonNull)
                .map(PhysicalPlace::getId)
                .filter(Objects::nonNull)
                .filter(id -> !id.isBlank())
                .filter(id -> finalPlaces.stream()
                        .filter(Objects::nonNull)
                        .anyMatch(place -> id.equals(place.getId()) &&
                                !isInaccessible(place) &&
                                (!needsAccessibility || isAccessible(place))))
                .collect(Collectors.toSet());

        Map<String, Set<String>> adjacency = new HashMap<>();
        for (Edge edge : edges) {
            if (edge == null || edge.getSource() == null || edge.getTarget() == null) {
                continue;
            }

            String from = edge.getSource();
            String to = edge.getTarget();
            if (!physicalPlaceIds.contains(from) || !physicalPlaceIds.contains(to)) {
                continue;
            }

            adjacency.computeIfAbsent(from, ignored -> new HashSet<>()).add(to);
            adjacency.computeIfAbsent(to, ignored -> new HashSet<>()).add(from);
        }

        return adjacency;
    }

    private boolean isAccessible(PhysicalPlace place) {
        if (place == null || place.getAttributes() == null) {
            return true;
        }

        Object accessible = place.getAttributes().get("accessible");
        Object isAccessible = place.getAttributes().get("is_accessible");

        if (Boolean.FALSE.equals(accessible)) {
            return false;
        }

        if (Boolean.FALSE.equals(isAccessible)) {
            return false;
        }

        return true;
    }

    private boolean isInaccessible(PhysicalPlace place) {
        if (place == null || place.getAttributes() == null) {
            return false;
        }

        Map<String, Object> attributes = place.getAttributes();
        Object hasStairs = attributes.get("has_stairs");
        Object accessible = attributes.get("accessible");
        Object isAccessible = attributes.get("is_accessible");
        Object state = attributes.get("state");
        Object status = attributes.get("status");

        if (Boolean.TRUE.equals(hasStairs) || Boolean.FALSE.equals(accessible)) {
            return true;
        }

        // Monitoring of temporary environmental conditions (e.g., cleaning/maintenance)
        if (Boolean.FALSE.equals(isAccessible)) {
            return true;
        }

        // Check for closed status/state (case-insensitive)
        if ((status instanceof String statusStr && "CLOSED".equalsIgnoreCase(statusStr.trim())) ||
                (state instanceof String stateStr && "CLOSED".equalsIgnoreCase(stateStr.trim()))) {
            return true;
        }

        return false;
    }

    private boolean isAccessibilityRequired(Map<String, Object> attributes) {
        if (attributes == null) return false;

        for (String key : new String[]{"needs_accessibility", "accessible", "wheelchair"}) {
            Object value = attributes.get(key);
            if (value instanceof Boolean bool && bool) {
                return true;
            }
            if (value instanceof String str && Boolean.parseBoolean(str)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Builds the navigation path and dynamically orders the target places based on the shortest reachable path.
     * @param currentPlaceId the participant's current location ID
     * @param targetPlaceIds list of target physical place IDs to visit
     * @param adjacency graph representation of the environment
     * @return {@link TourPathResult} containing the ordered target IDs and the full navigation path
     */
    private TourPathResult buildNavigationPathAndOrder(String currentPlaceId, List<String> targetPlaceIds, Map<String, Set<String>> adjacency) {
        List<String> fullPath = new ArrayList<>();
        List<String> orderedTargets = new ArrayList<>();

        fullPath.add(currentPlaceId);

        // Start from the current location and iteratively find the nearest unvisited target
        String currentNode = currentPlaceId;
        List<String> remainingTargets = new ArrayList<>(targetPlaceIds.stream()
                .filter(id -> !currentPlaceId.equals(id))
                .toList());

        // Iteratively find the nearest target and build the path
        while (!remainingTargets.isEmpty()) {
            List<String> bestPath = List.of();
            int nextTargetIndex = -1;

            for (int index = 0; index < remainingTargets.size(); index++) {
                String target = remainingTargets.get(index);
                List<String> path = findShortestPath(currentNode, target, adjacency);
                if (path.size() > 1 && (bestPath.isEmpty() || path.size() < bestPath.size())) {
                    bestPath = path;
                    nextTargetIndex = index;
                }
            }

            if (nextTargetIndex == -1 || bestPath.size() <= 1) {
                break;
            }

            fullPath.addAll(bestPath.subList(1, bestPath.size()));
            String visitedTarget = remainingTargets.get(nextTargetIndex);
            orderedTargets.add(visitedTarget);

            // Update the current node to the recently visited target
            currentNode = visitedTarget;
            remainingTargets.remove(nextTargetIndex);
        }

        return new TourPathResult(orderedTargets, fullPath);
    }

    /**
     * Breadth-First Search (BFS) for finding the shortest path between two nodes in the environment graph.
     *
     * @param start     starting node ID
     * @param goal      target node ID
     * @param adjacency graph adjacency map
     * @return path of node IDs from start to goal
     */
    private List<String> findShortestPath(String start, String goal, Map<String, Set<String>> adjacency) {
        if (start.equals(goal)) {
            return List.of(start);
        }

        Set<String> visited = new HashSet<>();
        ArrayDeque<List<String>> queue = new ArrayDeque<>();
        queue.add(List.of(start));
        visited.add(start);

        while (!queue.isEmpty()) {
            List<String> path = queue.poll();
            if (path == null || path.isEmpty()) {
                continue;
            }

            String node = path.get(path.size() - 1);
            if (goal.equals(node)) {
                return path;
            }

            for (String neighbor : adjacency.getOrDefault(node, Set.of())) {
                if (visited.add(neighbor)) {
                    List<String> nextPath = new ArrayList<>(path);
                    nextPath.add(neighbor);
                    queue.add(nextPath);
                }
            }
        }

        return List.of();
    }

    /**
     * Extracts a list of strings from the provided attribute map by evaluating multiple candidate keys in order.
     * @param attributes attribute map
     * @param keys       candidate key names in order of evaluation
     * @return extracted list of strings
     */
    private List<String> extractStringList(Map<String, Object> attributes, String... keys) {
        if (attributes == null || keys == null) {
            return List.of();
        }

        for (String key : keys) {
            Object rawValue = attributes.get(key);
            List<String> values = toStringList(rawValue);
            if (!values.isEmpty()) {
                return values;
            }
        }

        return List.of();
    }

    /**
     * Extracts preference groups from the participant's attributes, allowing for multiple candidate keys.
     * Each group is represented as a list of strings, and the method returns a list of these groups.
     * @param attributes participant attributes map
     * @param keys candidate keys to check for preference groups
     * @return list of preference groups, where each group is a list of strings
     */
    private List<List<String>> extractPreferenceGroups(Map<String, Object> attributes, String... keys) {
        if (attributes == null || keys == null) {
            return List.of();
        }

        // Iterate through candidate keys to find the first valid preference group structure
        for (String key : keys) {
            Object rawValue = attributes.get(key);
            if (!(rawValue instanceof List<?> list)
                    || list.stream().noneMatch(item -> item instanceof List<?>)) {
                continue;
            }

            List<List<String>> groups = list.stream()
                    .filter(item -> item instanceof List<?>)
                    .map(item -> ((List<?>) item).stream()
                            .filter(Objects::nonNull)
                            .map(Object::toString)
                            .map(String::trim)
                            .filter(value -> !value.isBlank())
                            .toList())
                    .filter(group -> !group.isEmpty())
                    .toList();
            if (!groups.isEmpty()) {
                return groups;
            }
        }

        return List.of();
    }

    /**
     * Transforms a raw object into a sanitized list of strings, handling various input types including List, Map, Iterable, and String.
     * @param rawValue raw object to transform
     * @return sanitized list of string items
     */
    private List<String> toStringList(Object rawValue) {
        if (rawValue == null) {
            return List.of();
        }

        // Handle List input
        if (rawValue instanceof List<?> list) {
            return list.stream()
                    .filter(Objects::nonNull)
                    .map(Object::toString)
                    .map(s -> s.replaceAll("[\\[\\]\"']", "").trim())
                    .filter(value -> !value.isBlank())
                    .toList();
        }

        // Handle Map input by extracting keys
        if (rawValue instanceof Map<?, ?> map) {
            return map.keySet().stream()
                    .filter(Objects::nonNull)
                    .map(Object::toString)
                    .map(s -> s.replaceAll("[\\[\\]\"']", "").trim())
                    .filter(value -> !value.isBlank())
                    .toList();
        }

        // Handle Iterable input (e.g., Set) by converting to List
        if (rawValue instanceof Iterable<?> iterable) {
            List<String> values = new ArrayList<>();
            for (Object value : iterable) {
                if (value == null) continue;

                String str = value.toString().replaceAll("[\\[\\]\"']", "").trim();
                if (!str.isBlank()) {
                    values.add(str);
                }
            }
            return values;
        }

        // Handle String input by splitting on commas and sanitizing
        if (rawValue instanceof String str) {
            String trimmed = str.replaceAll("[\\[\\]\"']", "").trim();
            if (trimmed.isBlank()) {
                return List.of();
            }

            if (trimmed.contains(",")) {
                return Stream.of(trimmed.split(","))
                        .map(String::trim)
                        .filter(value -> !value.isBlank())
                        .toList();
            }

            return List.of(trimmed);
        }

        return List.of();
    }

    /**
     * Creates an empty TourResponse with no preference groups or other data.
     * @return empty TourResponse
     */
    private TourResponse emptyTour() {
        return new TourResponse(
                List.of(),
                List.of()
        );
    }
}