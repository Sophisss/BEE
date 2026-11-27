# BEE Setup and Execution Guide

This guide covers the complete workflow: defining participant preferences and data, modeling the environment and BPMN process, starting BEE, and deploying and executing the process.

## 1. Choose a scenario and gather requirements

Before opening the modeler, decide:

- which participants take part in the process, and which are people or devices;
- which preferences or information each participant must provide before execution;
- which physical places exist, what properties they have, and how they are connected;
- which environmental conditions should let the process continue, wait, or take another path.

In BEE, user preferences are represented as participant attributes. The mobile app can display and update participant attributes retrieved from the engine; tags defined on physical places (`attributes.tags`) are available as suggested values. Use consistent names and values across preferences, environment attributes, and BPMN conditions/guards.

## 2. Model the environment

The environment consists of:

1. **Physical places**: areas on the map with an `id`, a name, polygon coordinates, and attributes. Add the data that the process will read or update here (for example, `purpose`, `occupied`, `lights`, or `tags`).
2. **Edges**: connections between physical places. Set source and target IDs to match the possible movements.
3. **Logical places**: dynamic groups of physical places defined by conditions on their attributes, such as “available rooms” or “dry areas.” Processes can use them as destinations or evaluate them in guards.
4. **Views**: groups of logical places used to organize and present the environment.
5. **Device placements** (optional): associate a BPMN participant with a logical place using `devicePlacements`. That participant must have an executable process, and the BPMN participant must have multiplicity configured. The engine starts one instance for each physical place matching the logical group.

Create or edit the environment with BPEnv Modeler (integrated into the BEE modeler) and use its export command to save it as JSON. The exported file contains `physicalPlaces`, `edges`, `logicalPlaces`, and `views`; `devicePlacements` is optional. The current interface does not include a device-placement editor, so add that section manually to the exported JSON if needed. The sample environments are useful for checking the expected structure and data types.

Before proceeding, check that:

- place IDs are unique and every edge references existing places;
- coordinates describe areas that match the map and GPS data, if used;
- attributes used in logical-place criteria or BPMN exist and have compatible values (strings, numbers, or booleans);
- logical places used as destinations match at least one physical place.

## 3. Model the BPMN process

In BEE Camunda Modeler, create a BPMN collaboration with a pool for each participant and mark the processes that the engine should start as executable. BEE provides these task types:

- **Movement**: moves a participant to a physical or logical destination;
- **Binding / Unbinding**: connects or disconnects participants;
- **Environmental**: applies an action to the environment;
- **Guards**: conditions that control whether an activity or flow can start or continue.

Expressions can refer to the current place with `myPlace()` and to logical places by name (for example, `Dirty Rooms.count`). Guards can also use participant attributes, including preferences set before execution. For concrete syntax and examples, refer to the BPMN files in `case_studies/`, especially `university/attendant-supervisor.bpmn` and `university/student-tutor.bpmn`.

Ensure that logical-place names used in destinations and guards match the environment, and that the BPMN flow handles cases where a guard is not yet satisfied. BEE tasks can wait until the required environmental condition becomes true.

For a participant confirmation in the mobile app, use a BPMN **User Task** and add the Camunda property `mobileConfirmation` with value `true` to that task. Its name appears as the confirmation button in Pending Actions. Completing it advances that specific task; model any environmental updates in subsequent environmental tasks. Ordinary user tasks without this property retain their existing behavior.
## 4. Choose how to load the environment

Choose **one** of the following options:

### Provided scenario

Open `camunda-bpmn-engine/src/main/resources/application.properties` and set, for example:

```properties
app.scenario=university
```

The value must match a file in `camunda-bpmn-engine/src/main/resources/envs/` (without `.json`). The engine loads both the environment and initial participants from that file. Restart the engine after changing the scenario or editing its file.

### Custom environment

Leave `app.scenario` empty or commented out, export your environment as JSON, and include **only one environment JSON file** among the BPMN deployment resources. After deployment, BEE applies the environment sections and, if present, the participants defined in the JSON.

If the BPMN depends on participants declared in the environment, include those participants in the JSON or ensure they are extracted from the BPMN collaboration. Do not include multiple environment JSON files in the same deployment: each file can replace the previously loaded data.

## 5. Install and start the components

Prerequisites: Node.js 18+, npm 9+, JDK 17, and Maven. From the repository root, run the one-time setup:

```bash
cd bpenv-modeler
npm install
npm run build

cd ../camunda-modeler
npm run install-all

cd ../camunda-bpmn-engine
mvn clean install
```

Then start the modeler and engine in separate terminals:

```bash
cd camunda-modeler
npm run dev:plugin:watch
```

```bash
cd camunda-bpmn-engine
mvn spring-boot:run
```

On the modeler's first startup, wait for the initial compilation if the window appears blank temporarily. The local engine listens on port `8082`.

| Service | Address |
|---|---|
| Camunda Cockpit | <http://localhost:8082/camunda/app/cockpit> |
| Camunda Tasklist | <http://localhost:8082/camunda/app/tasklist> |
| Camunda Engine REST | <http://localhost:8082/engine-rest> |

Keycloak and PostgreSQL in `docker-compose.yml` are not part of the standard local modeler and engine startup; start them separately only if your scenario or configuration requires them.

## 6. Deploy and start the process

1. Open the BPMN files that make up the collaboration in Camunda Modeler.
2. For a custom environment, add the JSON as an additional resource in the same deployment; for a preloaded scenario, deploy only the BPMN files.
3. Deploy the files to the local engine, using the REST endpoint `http://localhost:8082/engine-rest`.
4. Check in Cockpit that the process definition was deployed. For a deployment with JSON, verify that the engine loaded the environment by checking its startup/deployment logs and the mobile app's map.
5. Start a process instance. If the process requires an initial user choice, open the mobile app, select the participant, set the available attributes/preferences, and confirm to open the map.
6. During execution, use the mobile map to update the participant's position and, if applicable, environment attributes.

To run the mobile app locally, open another terminal:

```bash
cd bee-mobile-app
npm install
npm run web
```

Open the URL printed by Expo in the terminal.

On the **Connection** screen, the default Engine Base URL is `http://localhost:8082`. If the app is opened on a physical device, `localhost` refers to the device itself; enter an engine URL reachable from that device. Sending GPS coordinates from a phone browser requires HTTPS; alternatively, set the position manually on the map.

## 7. Quick checks and common issues

- **The map or place list is empty**: check `app.scenario` and the filename under `src/main/resources/envs/`, or confirm that the deployment includes the custom JSON.
- **A guard does not become true**: check attribute names, capitalization, values and types, as well as logical-place criteria; verify that at least one place matches.
- **The app cannot reach the engine or find participants**: check that the service on port `8082` is running and that the URL configured on the Connection screen is reachable from the device/app.
- **A device does not start**: check `devicePlacements`, the BPMN participant ID, participant multiplicity, and that the logical place contains physical places.
- **Preferences or parameters do not appear**: verify that the participant exists in the active instance and that process data/attributes were deployed and loaded before opening the setup screen.

For execution traces and BPMN examples, see `case_studies/`; for engine logs, see `camunda-bpmn-engine/logs/`.
