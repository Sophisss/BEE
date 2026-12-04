import React, {useState, useEffect, useMemo, useRef, useCallback} from 'react';
import {View, Text, TextInput, TouchableOpacity, ScrollView, ActivityIndicator, Platform, Modal, useWindowDimensions} from 'react-native';
import {NativeStackScreenProps} from '@react-navigation/native-stack';
import {RootStackParamList, Participant, PendingAction} from '../types/navigation';
import {PlaceAttributesCard} from '../components/PlaceAttributesCard';
import {LeafletMapView} from '../components/LeafletMapView';
import {LogicalPlacesPanel} from '../components/LogicalPlacesPanel';
import {PendingActionsCard} from '../components/PendingActionsCard';
import {POIList} from '../components/POIList';
import {EnvironmentData, Place} from '../types/environment';
import {
    fetchPhysicalPlacesApi,
    fetchLogicalPlacesApi,
    fetchEdgesApi,
    fetchParticipantPositionApi,
    fetchParticipantTourApi,
    refreshParticipantsApi,
    refreshPendingActionsApi,
    completePendingConfirmationApi,
    updateParticipantPositionFromCoordinatesApi,
    updateParticipantPositionApi,
    updatePlaceAttributeApi,
} from '../services/api';
import {
    buildTourStepsForMap,
    getTourUpdate,
    TourResult,
} from '../services/navigationService';
import {styles} from './MapScreen.styles';
import {getDeviceType, isDeviceParticipant} from '../utils/participantVisibility';
import {getChangedPlaceAttributes} from '../utils/placeAttributeUpdates';

type Props = NativeStackScreenProps<RootStackParamList, 'Map'>;

/**
 * Extended interface for Place to include additional attributes that may be present
 * in the API response but are not part of the base Place type.
 */
interface ExtendedPlace extends Place {
    attributes?: Record<string, any>;
    state?: string;
    status?: string;
    is_accessible?: boolean;
}

/**
 * Interface representing the structure of logical place data, which may include a name,
 * a list of contained place references, conditions for inclusion, and a logical operator.
 */
interface LogicalPlaceData {
    name?: string;
    contains?: string[];
    conditions?: {
        attribute: string;
        operator: string;
        value: unknown;
    }[];
    operator?: string;
}

/**
 * Checks whether a place is closed or inaccessible based on its status and attributes.
 */
const isPlaceClosed = (place?: Place): boolean => {
    if (!place) return false;
    const extPlace = place as ExtendedPlace;

    if (extPlace.state?.trim().toLowerCase() === 'closed') return true;
    if (extPlace.status?.trim().toLowerCase() === 'closed') return true;
    if (extPlace.is_accessible === false) return true;

    const attrs = extPlace.attributes || {};
    const stateAttr = String(attrs.state || '').trim().toLowerCase();
    const statusAttr = String(attrs.status || '').trim().toLowerCase();

    if (stateAttr === 'closed' || statusAttr === 'closed') return true;
    if (attrs.is_accessible === false || attrs.accessible === false) return true;
    if (attrs.has_stairs === true) return true;

    return false;
};

/**
 * Evaluates whether a given place satisfies a logical condition based on its attributes.
 * @param place The place to evaluate.
 * @param condition The logical condition to check against the place's attributes.
 */
const matchesLogicalCondition = (
    place: Place,
    condition: NonNullable<LogicalPlaceData['conditions']>[number]
): boolean => {
    const actualValue = place.attributes?.[condition.attribute];

    switch (condition.operator) {
        case '==':
            return actualValue != null && String(actualValue) === String(condition.value);
        case '!=':
            return actualValue == null || String(actualValue) !== String(condition.value);
        case '>':
        case '<':
        case '>=':
        case '<=': {
            const actualNumber = Number(actualValue);
            const expectedNumber = Number(condition.value);
            if (!Number.isFinite(actualNumber) || !Number.isFinite(expectedNumber)) return false;
            if (condition.operator === '>') return actualNumber > expectedNumber;
            if (condition.operator === '<') return actualNumber < expectedNumber;
            if (condition.operator === '>=') return actualNumber >= expectedNumber;
            return actualNumber <= expectedNumber;
        }
        default:
            return false;
    }
};

/**
 * Retrieves the IDs of places that are members of a given logical place.
 * @param logicalPlace The logical place to evaluate.
 * @param places The list of all available places.
 * @returns An array of place IDs that are members of the logical place.
 */
const getLogicalPlaceMemberIds = (
    logicalPlace: LogicalPlaceData,
    places: Place[]
): string[] => {
    if (Array.isArray(logicalPlace.contains)) {
        return logicalPlace.contains
            .map((reference) => places.find((place) => place.id === reference || place.name === reference)?.id)
            .filter((id): id is string => id !== undefined);
    }

    const conditions = logicalPlace.conditions ?? [];
    if (conditions.length === 0) return [];

    const matches = (place: Place) => logicalPlace.operator?.toUpperCase() === 'OR'
        ? conditions.some((condition) => matchesLogicalCondition(place, condition))
        : conditions.every((condition) => matchesLogicalCondition(place, condition));

    return places.filter(matches).map((place) => place.id);
};

/**
 * MapScreen component that displays a map with participants, places and navigation features.
 */
export const MapScreen: React.FC<Props> = ({route}) => {
    const {width: windowWidth} = useWindowDimensions();
    const isWideLayout = Platform.OS === 'web' && windowWidth >= 768;
    const [panelsHeight, setPanelsHeight] = useState<number>();
    const [participants, setParticipants] = useState<Participant[]>(route.params?.participants || []);
    const [activeParticipantId, setActiveParticipantId] = useState<string>(
        () => participants.find((p) => p.id === route.params?.activeParticipantId && !isDeviceParticipant(p))?.id
            || participants.find((p) => !isDeviceParticipant(p))?.id || ''
    );
    const [routeParticipantId, setRouteParticipantId] = useState(activeParticipantId);
    const routeParticipantIdRef = useRef(routeParticipantId);
    routeParticipantIdRef.current = routeParticipantId;
    const activeParticipantIdRef = useRef(activeParticipantId);
    activeParticipantIdRef.current = activeParticipantId;
    const [showDevices, setShowDevices] = useState(false);
    const [selectedDeviceId, setSelectedDeviceId] = useState('');
    const [devicePositionInput, setDevicePositionInput] = useState('');
    const selectableParticipants = useMemo(
        () => participants.filter((participant) => !isDeviceParticipant(participant)),
        [participants]
    );
    const positionableDevices = useMemo(
        () => participants.filter((participant) =>
            isDeviceParticipant(participant)
                && participant.processActive === true
                && participant.positionFixed !== true
        ),
        [participants]
    );
    const selectedDevice = positionableDevices.find((device) => device.id === selectedDeviceId);

    useEffect(() => {
        if (!selectableParticipants.some((p) => p.id === activeParticipantId)) {
            setActiveParticipantId(selectableParticipants[0]?.id || '');
        }
    }, [selectableParticipants, activeParticipantId]);

    useEffect(() => {
        const requestedId = route.params?.activeParticipantId;
        if (requestedId) {
            setRouteParticipantId(requestedId);
        } else if (!routeParticipantId && selectableParticipants.length > 0) {
            setRouteParticipantId(selectableParticipants[0].id);
        }
    }, [route.params?.activeParticipantId, routeParticipantId, selectableParticipants]);

    // Ensure a valid device is selected when the list of positionable devices changes
    useEffect(() => {
        if (!positionableDevices.some((device) => device.id === selectedDeviceId)) {
            setSelectedDeviceId(positionableDevices[0]?.id || '');
        }
    }, [positionableDevices, selectedDeviceId]);

    // Synchronize the device position input field with the selected device's current place
    useEffect(() => {
        setDevicePositionInput(selectedDevice?.currentPlaceId || '');
    }, [selectedDeviceId, selectedDevice?.currentPlaceId]);

    const [environment, setEnvironment] = useState<EnvironmentData>({places: [], edges: []});
    const [positionInput, setPositionInput] = useState('');
    const [latitudeInput, setLatitudeInput] = useState('');
    const [longitudeInput, setLongitudeInput] = useState('');
    const [logicalPlaces, setLogicalPlaces] = useState<Record<string, string[]>>({});
    const [pendingActions, setPendingActions] = useState<PendingAction[]>([]);
    const [completingActionId, setCompletingActionId] = useState<string | null>(null);
    const [loadingActions, setLoadingActions] = useState<boolean>(false);
    const [actionError, setActionError] = useState<string | null>(null);
    const [isUpdatingPosition, setIsUpdatingPosition] = useState<boolean>(false);
    const [draftAttributes, setDraftAttributes] = useState<Record<string, any>>({});
    const [editedAttributeKeys, setEditedAttributeKeys] = useState<Set<string>>(new Set());
    const editingOriginalAttributesRef = useRef<Record<string, unknown>>({});
    const [isEditingAttributes, setIsEditingAttributes] = useState<boolean>(false);
    const [isSavingAttributes, setIsSavingAttributes] = useState<boolean>(false);
    const [activeTour, setActiveTour] = useState<TourResult | null>(null);
    const activeTourRef = useRef(activeTour);
    const [isPlaceDropdownOpen, setIsPlaceDropdownOpen] = useState<boolean>(false);

    // --- REFS FOR POLLING & TRACKING ---
    const lastManualMoveTimeRef = useRef<number>(0);
    const positionRevisionRef = useRef(0);
    const attributeRevisionRef = useRef(0);
    const isSavingAttributesRef = useRef(false);
    const isSwitchingParticipantRef = useRef<boolean>(false);
    const lastPositionRef = useRef<string | undefined>(undefined);
    const unavailablePlacesRef = useRef<Set<string> | null>(null);

    // --- TRACK VISITED PLACES FOR GRAY PATH ---
    const [visitedPlaceIds, setVisitedPlaceIds] = useState<string[]>([]);

    // --- CUSTOM ALERT MODAL STATE ---
    const [alertModal, setAlertModal] = useState<{ visible: boolean; title: string; message: string }>({
        visible: false,
        title: '',
        message: '',
    });

    /**
     * Triggers a custom styled alert modal.
     */
    const triggerAlert = (title: string, message: string) => {
        setAlertModal({visible: true, title, message});
    };

    /**
     * Handles the logic for notifying the user when they move off course or reach the last destination.
     * @param previousTour The tour state before the user's movement.
     * @param updatedTour The tour state after the user's movement.
     * @param position The user's current position.
     */
    const notifyOffCourseMove = (previousTour: TourResult, updatedTour: TourResult, position: string) => {
        const remainingTargets = previousTour.targetPlaceIds.filter((id) => id !== position);
        if (previousTour.targetPlaceIds.length > 0 && remainingTargets.length === 0) {
            triggerAlert('📍 Position Updated', 'You reached the last destination on your itinerary.');
        } else if (updatedTour.navigationPath[0] !== position || updatedTour.navigationPath.length < 2) {
            triggerAlert('⚠️ Route Unavailable', 'Your position changed, but a route to the remaining destinations could not be calculated.');
        } else {
            triggerAlert('📍 Position Updated', 'You moved off the scheduled route. The itinerary has been recalculated from your new position!');
        }
    };

    const activeParticipant = participants.find((p) => p.id === activeParticipantId);
    const routeParticipant = participants.find((p) => p.id === routeParticipantId);
    const currentPlace = environment.places.find((p) => p.id === activeParticipant?.currentPlaceId);
    const [selectedPlaceId, setSelectedPlaceId] = useState<string>('');

    // Synchronize selection state when the user's current place changes
    useEffect(() => {
        if (currentPlace?.id) {
            setSelectedPlaceId(currentPlace.id);
        }
    }, [currentPlace?.id]);

    // Track visited places for the route participant, ensuring no duplicates are added
    useEffect(() => {
        if (routeParticipant?.currentPlaceId && routeParticipant.currentPlaceId !== 'null') {
            setVisitedPlaceIds((prev) => {
                if (!prev.includes(routeParticipant.currentPlaceId)) {
                    return [...prev, routeParticipant.currentPlaceId];
                }
                return prev;
            });
        }
    }, [routeParticipantId, routeParticipant?.currentPlaceId]);

    /**
     * Handles the selection of a place from the dropdown list,
     * updating the selected place state and closing the dropdown.
     * @param placeId The ID of the place selected from the list.
     */
    const handleSelectPlaceFromList = (placeId: string) => {
        setSelectedPlaceId(placeId);
        setIsPlaceDropdownOpen(false);
    };

    /**
     * Determines the currently selected place based on the selectedPlaceId, the user's current place,
     * or defaults to the first available place in the environment.
     */
    const selectedPlace = useMemo(() => {
        if (!environment.places.length) return undefined;
        return environment.places.find((p) => p.id === selectedPlaceId) || currentPlace || environment.places[0];
    }, [environment.places, selectedPlaceId, currentPlace]);
    const selectedPlaceRef = useRef(selectedPlace?.id);
    selectedPlaceRef.current = selectedPlace?.id;

    // Reset editing state and sync draft attributes when selecting a different place
    useEffect(() => {
        setIsEditingAttributes(false);
        setEditedAttributeKeys(new Set());
        if (selectedPlace) {
            setDraftAttributes(selectedPlace.attributes || {});
        }
    }, [selectedPlace?.id]);

    // Synchronize place attributes from server polling ONLY IF the user is not actively editing
    useEffect(() => {
        if (!selectedPlace || isEditingAttributes) return;
        setDraftAttributes(selectedPlace.attributes || {});
    }, [selectedPlace?.attributes, isEditingAttributes]);

    // Initial load
    useEffect(() => {
        let isMounted = true;

        const loadInitialScreenData = async () => {
            const attributeRevision = attributeRevisionRef.current;
            try {
                const [ppData, edgesData, rawLpData] = await Promise.all([
                    fetchPhysicalPlacesApi(),
                    fetchEdgesApi(),
                    fetchLogicalPlacesApi(),
                ]);

                if (!isMounted || attributeRevision !== attributeRevisionRef.current) return;

                setEnvironment({
                    places: ppData && ppData.length > 0 ? ppData : [],
                    edges: edgesData && edgesData.length > 0 ? edgesData : [],
                });

                if (unavailablePlacesRef.current === null) {
                    unavailablePlacesRef.current = new Set(
                        ppData.filter((place: Place) => isPlaceClosed(place)).map((place: Place) => place.id)
                    );
                }

                if (rawLpData && rawLpData.length > 0) {
                    const normalizedLp: Record<string, string[]> = {};
                    rawLpData.forEach((logicalGroup: LogicalPlaceData) => {
                        const groupName = logicalGroup.name || 'Uncategorized';
                        normalizedLp[groupName] = getLogicalPlaceMemberIds(logicalGroup, ppData);
                    });
                    setLogicalPlaces(normalizedLp);
                }
            } catch (error) {
                console.warn('Error during initial MapScreen load:', error);
            }
        };

        loadInitialScreenData().catch(e => console.warn('Error loading initial data:', e));

        return () => {
            isMounted = false;
        };
    }, []);

    // Load the app user's tour independently of the participant selected in the controls.
    useEffect(() => {
        positionRevisionRef.current += 1;
        setActiveTour(null);
        activeTourRef.current = null;
        unavailablePlacesRef.current = environment.places.length > 0
            ? new Set(environment.places.filter(isPlaceClosed).map((place) => place.id))
            : null;
        lastManualMoveTimeRef.current = 0;
        setAlertModal((previous) => ({...previous, visible: false}));
        if (!routeParticipantId) {
            isSwitchingParticipantRef.current = false;
            setVisitedPlaceIds([]);
            return;
        }

        isSwitchingParticipantRef.current = true;
        lastPositionRef.current = routeParticipant?.currentPlaceId;
        const initialVisited = routeParticipant?.currentPlaceId && routeParticipant.currentPlaceId !== 'null'
            ? [routeParticipant.currentPlaceId] : [];
        setVisitedPlaceIds(initialVisited);

        let isMounted = true;

        const loadInitialTourAndData = async () => {
            try {
                const tour = await fetchParticipantTourApi(routeParticipantId);

                if (isMounted) {
                    if (tour) setActiveTour(tour);
                }
            } catch (error) {
                console.warn('Failed to load the app user tour:', error);
            } finally {
                if (isMounted) {
                    isSwitchingParticipantRef.current = false;
                }
            }
        };

        loadInitialTourAndData().catch(e => console.warn('Error switching participant:', e));

        return () => {
            isMounted = false;
        };
    }, [routeParticipantId]);

    // --- BUILD TOUR STEPS FOR MAP ---
    const activeTourSteps = useMemo(() => {
        if (!activeTour) return [];
        return buildTourStepsForMap(activeTour, environment.places);
    }, [activeTour, environment.places]);

    useEffect(() => {
        activeTourRef.current = activeTour;
    }, [activeTour]);

    /**
     * Combines the active tour steps with any previously visited places to create a comprehensive route for display on the map.
     */
    const combinedMapSteps = useMemo(() => {
        const hasPois = activeTour?.targetPlaceIds && activeTour.targetPlaceIds.length > 0;

        if (!hasPois) {
            return activeTourSteps;
        }

        const currentStartPlaceId = activeTourSteps[0]?.placeId;
        const pastVisitedIds = visitedPlaceIds.filter((id) => id !== currentStartPlaceId);

        const visitedSteps = pastVisitedIds
            .map((id) => environment.places.find((p) => p.id === id))
            .filter((p): p is Place => p !== undefined)
            .map((p, index) => {
                const extPlace = p as any;
                const coords = extPlace.coordinates;

                let lat;
                let lng;

                if (Array.isArray(coords) && coords.length >= 2) {
                    lat = Number(coords[0]);
                    lng = Number(coords[1]);
                } else if (coords && typeof coords === 'object') {
                    lat = Number(coords.latitude ?? coords.lat ?? 0);
                    lng = Number(coords.longitude ?? coords.lng ?? 0);
                } else {
                    lat = Number(extPlace.latitude ?? extPlace.lat ?? 0);
                    lng = Number(extPlace.longitude ?? extPlace.lng ?? 0);
                }

                return {
                    placeId: p.id,
                    latitude: lat,
                    longitude: lng,
                    order: index + 1,
                };
            });
        return [...visitedSteps, ...activeTourSteps];
    }, [visitedPlaceIds, activeTourSteps, environment.places, activeTour]);

    useEffect(() => {
        setPositionInput(activeParticipant?.currentPlaceId || '');
    }, [activeParticipantId, activeParticipant?.currentPlaceId]);

    // --- REFRESH PENDING ACTIONS HELPERS ---

    /**
     * Reloads the pending actions for the active participant, optionally showing a loading indicator.
     * @param showLoading Whether to show a loading indicator while fetching the actions.
     */
    const reloadPendingActions = useCallback(async (showLoading = false) => {
        if (!activeParticipantId) return;
        if (showLoading) setLoadingActions(true);
        setActionError(null);
        try {
            const actions = await refreshPendingActionsApi(activeParticipantId);
            if (activeParticipantIdRef.current === activeParticipantId) setPendingActions(actions);
        } catch (error) {
            if (activeParticipantIdRef.current === activeParticipantId) {
                setActionError('Unable to retrieve pending actions');
                setPendingActions([]);
            }
        } finally {
            if (showLoading && activeParticipantIdRef.current === activeParticipantId) setLoadingActions(false);
        }
    }, [activeParticipantId]);

    /**
     * Handles the confirmation of a pending action for the active participant.
     * @param taskId The ID of the pending action to confirm.
     * @param selectedValue The value selected by the participant for the pending action.
     */
    const handleConfirmAction = async (taskId: string, selectedValue?: string) => {
        if (!activeParticipantId || completingActionId) return;
        const participantId = activeParticipantId;
        setCompletingActionId(taskId);
        setActionError(null);
        try {
            await completePendingConfirmationApi(participantId, taskId, selectedValue);
            if (activeParticipantIdRef.current === participantId) {
                await reloadPendingActions(false);
            }
        } catch (error) {
            if (activeParticipantIdRef.current === participantId) {
                setActionError(error instanceof Error ? error.message : 'Unable to confirm action');
            }
        } finally {
            setCompletingActionId(null);
        }
    };

    /**
     * Waits for new pending actions to appear for a participant, retrying the fetch up to a maximum number of attempts.
     * @param participantId The ID of the participant for whom to fetch pending actions.
     * @param maxAttempts The maximum number of attempts to fetch pending actions before giving up.
     */
    const waitForNewPendingActions = async (participantId: string, maxAttempts = 5) => {
        for (let attempt = 0; attempt < maxAttempts; attempt++) {
            const actions = await refreshPendingActionsApi(participantId).catch(() => []);
            if (actions && actions.length > 0) {
                return actions;
            }
            await new Promise((resolve) => setTimeout(resolve, 350));
        }
        return await refreshPendingActionsApi(participantId).catch(() => []);
    };

    // --- PERIODIC ENVIRONMENT POLLING & AUTOMATIC RE-ROUTING ---
    useEffect(() => {
        let cancelled = false;
        let fetching = false;
        const fetchEnvironmentData = async () => {
            if (fetching || isSwitchingParticipantRef.current || isSavingAttributesRef.current) return;
            fetching = true;
            const positionRevision = positionRevisionRef.current;
            const attributeRevision = attributeRevisionRef.current;
            try {
                const [ppData, edgesData, rawLpData, participantsList] = await Promise.all([
                    fetchPhysicalPlacesApi(),
                    fetchEdgesApi(),
                    fetchLogicalPlacesApi(),
                    refreshParticipantsApi(),
                ]);
                if (cancelled || positionRevision !== positionRevisionRef.current
                    || attributeRevision !== attributeRevisionRef.current) return;

                setEnvironment((prev) => ({
                    ...prev,
                    places: ppData && ppData.length > 0 ? ppData : prev.places,
                    edges: edgesData && edgesData.length > 0 ? edgesData : prev.edges,
                }));

                const now = Date.now();
                const isRecentlyMoved = now - lastManualMoveTimeRef.current < 4000;

                setParticipants((prev) =>
                    participantsList.map((serverP) => {
                        const localP = prev.find((p) => p.id === serverP.id);
                        const serverHasNull = !serverP.currentPlaceId || serverP.currentPlaceId === 'null';
                        const localHasValue = !!localP?.currentPlaceId && localP.currentPlaceId !== 'null';

                        if (((isRecentlyMoved && serverP.id === routeParticipantId) || serverHasNull) && localHasValue) {
                            return {
                                ...serverP,
                                currentPlaceId: localP.currentPlaceId,
                            };
                        }
                        return serverP;
                    })
                );

                if (rawLpData && rawLpData.length > 0) {
                    const normalizedLp: Record<string, string[]> = {};
                    rawLpData.forEach((logicalGroup: LogicalPlaceData) => {
                        const groupName = logicalGroup.name || 'Uncategorized';
                        normalizedLp[groupName] = getLogicalPlaceMemberIds(logicalGroup, ppData);
                    });
                    setLogicalPlaces(normalizedLp);
                }

                await reloadPendingActions(false);
                if (cancelled || positionRevision !== positionRevisionRef.current
                    || attributeRevision !== attributeRevisionRef.current || !routeParticipantId) return;

                const freshParticipant = participantsList?.find((p) => p.id === routeParticipantId);
                const freshPos = isRecentlyMoved ? lastPositionRef.current : freshParticipant?.currentPlaceId;
                const currentUnavailableSet = new Set(
                    ppData.filter((p: Place) => isPlaceClosed(p)).map((p: Place) => p.id)
                );
                const updatedTour = await fetchParticipantTourApi(routeParticipantId);
                if (cancelled || positionRevision !== positionRevisionRef.current
                    || attributeRevision !== attributeRevisionRef.current) return;
                const previousTour = activeTourRef.current;
                const update = getTourUpdate(
                    previousTour, updatedTour, lastPositionRef.current, freshPos,
                    unavailablePlacesRef.current, currentUnavailableSet
                );

                if (update.positionChanged && freshPos) {
                    setVisitedPlaceIds((prev) => (prev.includes(freshPos) ? prev : [...prev, freshPos]));
                }
                if (update.shouldUpdate) {
                    setActiveTour(updatedTour);
                    activeTourRef.current = updatedTour;
                }
                if (update.closedPlaceId) {
                    const name = ppData.find((p: Place) => p.id === update.closedPlaceId)?.name || update.closedPlaceId;
                    if (updatedTour.targetPlaceIds.length === 0 || updatedTour.navigationPath.length < 2) {
                        triggerAlert('⚠️ Route Blocked', `Place "${name}" on your route is closed. Remaining destinations may be unreachable.`);
                    } else {
                        triggerAlert('⚠️ Route Recalculated', `Place "${name}" on your route is closed. Your itinerary has been updated.`);
                    }
                } else if (update.reopenedPlaceId) {
                    const name = ppData.find((p: Place) => p.id === update.reopenedPlaceId)?.name || update.reopenedPlaceId;
                    triggerAlert('🟢 Place Reopened', `Place "${name}" is accessible again. Your itinerary has been updated.`);
                } else if (update.positionChanged && lastPositionRef.current && lastPositionRef.current !== 'null'
                    && freshPos && previousTour?.navigationPath.length
                    && !previousTour.navigationPath.includes(freshPos)) {
                    notifyOffCourseMove(previousTour, updatedTour, freshPos);
                }

                if (freshPos && freshPos !== 'null') lastPositionRef.current = freshPos;
                unavailablePlacesRef.current = currentUnavailableSet;
            } catch (err) {
                console.warn('Backend fetch error:', err);
            } finally {
                fetching = false;
            }
        };

        fetchEnvironmentData().catch(e => console.warn('Error fetching environment data:', e));
        const interval = setInterval(fetchEnvironmentData, 3000);
        return () => {
            cancelled = true;
            clearInterval(interval);
        };
    }, [routeParticipantId, reloadPendingActions]);

    // --- FETCH PENDING ACTIONS ON PARTICIPANT CHANGE ---

    // Reset pending actions and errors when the active participant changes
    useEffect(() => {
        setPendingActions([]);
        setActionError(null);
    }, [activeParticipantId]);

    // Reload pending actions whenever the active participant or their current place changes
    useEffect(() => {
        reloadPendingActions(true).catch(e => console.warn('Error reloading pending actions:', e));
    }, [activeParticipantId, activeParticipant?.currentPlaceId, reloadPendingActions]);

    /**
     * Updates the local state of a participant's position without immediately syncing to the server.
     * @param participantId The ID of the participant whose position is being updated.
     * @param placeId The ID of the place to which the participant is being moved.
     */
    const updateParticipantLocalPosition = (participantId: string, placeId: string) => {
        if (participantId === routeParticipantId) {
            lastManualMoveTimeRef.current = Date.now();
            lastPositionRef.current = placeId;
            positionRevisionRef.current += 1;
        }
        setParticipants((prev) =>
            prev.map((participant) =>
                participant.id === participantId ? {...participant, currentPlaceId: placeId} : participant
            )
        );

        if (participantId === activeParticipantId) {
            setPositionInput(placeId);
        }
    };

    /**
     * Moves the active participant to a specified target place, updating both local state and the server.
     * @param targetPlaceId The ID of the place to which the active participant should be moved.
     */
    const moveActiveParticipant = async (targetPlaceId: string) => {
        if (!activeParticipantId) return;
        if (targetPlaceId === activeParticipant?.currentPlaceId) return;

        const allPlannedPlaceIds = activeTourSteps.map((s) => s.placeId);
        const previousTour = activeTourRef.current;
        const isRouteParticipant = activeParticipantId === routeParticipantId;
        const isOffCourseMove = isRouteParticipant && allPlannedPlaceIds.length > 0 && !allPlannedPlaceIds.includes(targetPlaceId);

        if (isRouteParticipant) {
            setVisitedPlaceIds((prev) =>
                prev.includes(targetPlaceId) ? prev : [...prev, targetPlaceId]
            );
        }

        updateParticipantLocalPosition(activeParticipantId, targetPlaceId);
        setIsUpdatingPosition(true);
        setLoadingActions(true);

        try {
            await updateParticipantPositionApi(activeParticipantId, targetPlaceId);

            if (isRouteParticipant) {
                const updatedTour = await fetchParticipantTourApi(routeParticipantId);
                if (routeParticipantIdRef.current !== routeParticipantId) return;
                setActiveTour(updatedTour);

                if (isOffCourseMove && previousTour) {
                    notifyOffCourseMove(previousTour, updatedTour, targetPlaceId);
                }
            }

            const updatedActions = await waitForNewPendingActions(activeParticipantId);
            if (activeParticipantIdRef.current === activeParticipantId) setPendingActions(updatedActions);

        } catch (error) {
            if (activeParticipantIdRef.current === activeParticipantId) {
                triggerAlert('Synchronization Error', 'Position updated locally, but server sync failed.');
            }
        } finally {
            setIsUpdatingPosition(false);
            setLoadingActions(false);
        }
    };

    /**
     * Moves the selected device to a new place based on user input, updating both local state and the server.
     */
    const moveSelectedDevice = async () => {
        if (!selectedDevice) return;

        const trimmed = devicePositionInput.trim().toLowerCase();
        if (!trimmed) return;

        const found = environment.places.find(
            (place) => place.id.toLowerCase() === trimmed
                || (place.name && place.name.toLowerCase().includes(trimmed))
        );
        if (!found) {
            triggerAlert('Place Not Found', `No matching places found for "${devicePositionInput}".`);
            setDevicePositionInput(selectedDevice.currentPlaceId || '');
            return;
        }

        setIsUpdatingPosition(true);
        try {
            await updateParticipantPositionApi(selectedDevice.id, found.id);
            setParticipants((previous) => previous.map((participant) =>
                participant.id === selectedDevice.id
                    ? {...participant, currentPlaceId: found.id}
                    : participant
            ));
            setDevicePositionInput(found.id);
        } catch {
            triggerAlert('Synchronization Error', 'Unable to update device position on the server.');
        } finally {
            setIsUpdatingPosition(false);
        }
    };

    /**
     * Fetches the current position of the active participant from the server and updates local state accordingly.
     */
    const loadCurrentPosition = async () => {
        if (!activeParticipantId) return;

        try {
            setIsUpdatingPosition(true);
            const position = await fetchParticipantPositionApi(activeParticipantId);
            setPositionInput(position || '');
            setParticipants((previous) => previous.map((participant) =>
                participant.id === activeParticipantId ? {...participant, currentPlaceId: position || ''} : participant
            ));
            await reloadPendingActions(false);
        } catch (error) {
            triggerAlert('Synchronization Error', 'Unable to retrieve current position from server.');
        } finally {
            setIsUpdatingPosition(false);
        }
    };

    /**
     * Handles manual movement of the active participant to a new place based on user input.
     */
    const handleManualMove = async () => {
        const trimmed = positionInput.trim().toLowerCase();
        if (!trimmed) return;

        const found = environment.places.find(
            (p) => p.id.toLowerCase() === trimmed || (p.name && p.name.toLowerCase().includes(trimmed))
        );

        if (found) {
            await moveActiveParticipant(found.id);
        } else {
            triggerAlert('Place Not Found', `No matching places found for "${positionInput}".`);
            setPositionInput(activeParticipant?.currentPlaceId || '');
        }
    };

    /**
     * Uses the phone's GPS to set the latitude and longitude inputs.
     */
    const usePhoneGps = () => {
        if (typeof navigator === 'undefined' || !navigator.geolocation) {
            triggerAlert('GPS Unavailable', 'Geolocation is not supported in this environment.');
            return;
        }

        navigator.geolocation.getCurrentPosition(
            (pos) => {
                setLatitudeInput(pos.coords.latitude.toFixed(6));
                setLongitudeInput(pos.coords.longitude.toFixed(6));
            },
            (error) => {
                triggerAlert('GPS Error', error.message);
            },
            {enableHighAccuracy: true, timeout: 10000, maximumAge: 10000}
        );
    };

    /**
     * Sets the active participant's position based on the provided latitude and longitude inputs.
     */
    const handleSetPositionFromCoordinates = async () => {
        if (!activeParticipantId) return;

        const latitude = Number(latitudeInput);
        const longitude = Number(longitudeInput);
        if (!Number.isFinite(latitude) || !Number.isFinite(longitude)) {
            triggerAlert('Invalid Coordinates', 'Latitude and Longitude must be valid numbers.');
            return;
        }

        setIsUpdatingPosition(true);
        setLoadingActions(true);
        try {
            const resolvedPlaceId = await updateParticipantPositionFromCoordinatesApi(
                activeParticipantId,
                latitude,
                longitude
            );
            if (activeParticipantIdRef.current !== activeParticipantId) return;

            if (resolvedPlaceId) {
                const isRouteParticipant = activeParticipantId === routeParticipantId;
                const previousTour = activeTourRef.current;
                const isOffCourseMove = isRouteParticipant && activeParticipant?.currentPlaceId
                    && activeParticipant.currentPlaceId !== 'null'
                    && activeParticipant.currentPlaceId !== resolvedPlaceId
                    && activeTourSteps.length > 0
                    && !activeTourSteps.some((step) => step.placeId === resolvedPlaceId);
                if (isRouteParticipant) {
                    setVisitedPlaceIds((prev) =>
                        prev.includes(resolvedPlaceId) ? prev : [...prev, resolvedPlaceId]
                    );
                }

                updateParticipantLocalPosition(activeParticipantId, resolvedPlaceId);

                if (isRouteParticipant) {
                    const updatedTour = await fetchParticipantTourApi(routeParticipantId);
                    if (routeParticipantIdRef.current !== routeParticipantId) return;
                    if (updatedTour) setActiveTour(updatedTour);
                    if (isOffCourseMove && previousTour) {
                        notifyOffCourseMove(previousTour, updatedTour, resolvedPlaceId);
                    }
                }

                const updatedActions = await waitForNewPendingActions(activeParticipantId);
                if (activeParticipantIdRef.current === activeParticipantId) setPendingActions(updatedActions);
            } else {
                updateParticipantLocalPosition(activeParticipantId, '');
            }

            if (!resolvedPlaceId) {
                triggerAlert('Position Update', 'No matching place found for the provided coordinates.');
            }
        } catch (error) {
            if (activeParticipantIdRef.current === activeParticipantId) {
                triggerAlert('Synchronization Error', 'Position sync failed on backend server.');
            }
        } finally {
            setIsUpdatingPosition(false);
            setLoadingActions(false);
        }
    };

    /**
     * Saves all edited attributes for the currently selected place, sending updates to the server and handling any errors or refreshes needed.
     */
    const handleSaveAllAttributes = async () => {
        if (!selectedPlace) return;
        const placeId = selectedPlace.id;
        const changedAttributes = getChangedPlaceAttributes(
            editingOriginalAttributesRef.current, draftAttributes, editedAttributeKeys
        );
        const entries = Object.entries(changedAttributes);
        if (entries.length === 0) {
            setEditedAttributeKeys(new Set());
            setIsEditingAttributes(false);
            return;
        }

        if (isSavingAttributesRef.current) return;
        isSavingAttributesRef.current = true;
        attributeRevisionRef.current += 1;
        setIsSavingAttributes(true);
        try {
            const results = await Promise.allSettled(
                entries.map(([key, value]) => updatePlaceAttributeApi(placeId, key, value))
            );
            const failedKeys = entries
                .filter((_, index) => results[index].status === 'rejected')
                .map(([key]) => key);
            results.forEach((result, index) => {
                if (result.status === 'rejected') {
                    console.warn(`Failed to update attribute ${entries[index][0]}:`, result.reason);
                }
            });

            let refreshFailed = false;
            try {
                const freshPlace = (await fetchPhysicalPlacesApi()).find((place: Place) => place.id === placeId);
                if (!freshPlace) throw new Error(`Place ${placeId} not found after saving`);
                setEnvironment((prev) => ({
                    ...prev,
                    places: prev.places.map((place) => place.id === placeId ? freshPlace : place),
                }));
            } catch (error) {
                refreshFailed = true;
                console.warn('Failed to refresh place attributes after saving:', error);
                const savedAttributes = Object.fromEntries(
                    entries.filter((_, index) => results[index].status === 'fulfilled')
                );
                setEnvironment((prev) => ({
                    ...prev,
                    places: prev.places.map((place) => place.id === placeId
                        ? {...place, attributes: {...place.attributes, ...savedAttributes}}
                        : place),
                }));
            }

            if (selectedPlaceRef.current === placeId) {
                setEditedAttributeKeys(new Set(failedKeys));
                setIsEditingAttributes(failedKeys.length > 0);
            }
            if (failedKeys.length > 0) {
                triggerAlert('Update Failed',
                    `Could not confirm updates for ${selectedPlace.name || placeId}: ${failedKeys.join(', ')}. Some changes may have been applied; check the current values before retrying.`);
            } else if (refreshFailed) {
                triggerAlert('Refresh Failed',
                    `The updates for ${selectedPlace.name || placeId} were sent, but the latest place attributes could not be retrieved.`);
            }
        } catch (error) {
            console.warn('Failed to save place attributes:', error);
            triggerAlert('Update Failed',
                `Could not save attributes for ${selectedPlace.name || placeId}. Check the current values before retrying.`);
        } finally {
            isSavingAttributesRef.current = false;
            setIsSavingAttributes(false);
        }
    };

    /**
     * Calculates and returns a list of places that are directly connected to the current place via edges in the environment graph.
     */
    const adjacentPlaces = useMemo(() => {
        if (!currentPlace) return [];
        const found = environment.edges
            .filter((e) => e.source === currentPlace.id || e.target === currentPlace.id)
            .map((e) => environment.places.find((p) => p.id === (e.source === currentPlace.id ? e.target : e.source)))
            .filter((p): p is Place => p !== undefined);
        return Array.from(new Map(found.map((p) => [p.id, p])).values());
    }, [environment, currentPlace]);

    return (
        <View style={styles.container}>
            <ScrollView contentContainerStyle={styles.scrollContent}>
                <Text style={styles.headerTitle}>Interactive Map</Text>
                <Text style={styles.headerSubtitle}>
                    Simulate participant movements and manage local place attributes in real time.
                </Text>
                <TouchableOpacity
                    style={[styles.deviceToggle, showDevices && styles.deviceToggleActive]}
                    onPress={() => setShowDevices((visible) => !visible)}
                    accessibilityRole="button"
                    accessibilityState={{checked: showDevices}}
                    accessibilityLabel={showDevices ? 'Hide sensors and actuators on the map' : 'Show sensors and actuators on the map'}
                >
                    <Text style={styles.deviceToggleText}>
                        {showDevices ? 'Hide sensors & actuators' : 'Show sensors & actuators'}
                    </Text>
                </TouchableOpacity>
                {showDevices && <Text style={styles.deviceHint}>Purple badges group devices by place. Tap a badge for details.</Text>}
                {showDevices && positionableDevices.length > 0 && (
                    <View style={styles.manualCard}>
                        <Text style={styles.manualTitle}>SET POSITION FOR A NON-FIXED DEVICE</Text>
                        <ScrollView horizontal showsHorizontalScrollIndicator={false}>
                            {positionableDevices.map((device) => {
                                const isSelected = device.id === selectedDeviceId;
                                const deviceType = getDeviceType(device);
                                return (
                                    <TouchableOpacity
                                        key={device.id}
                                        style={[styles.participantTab, isSelected && styles.activeTab]}
                                        onPress={() => setSelectedDeviceId(device.id)}
                                    >
                                        <Text style={[styles.tabText, isSelected && styles.activeTabText]}>
                                            {deviceType === 'sensor' ? 'Sensor' : 'Actuator'}: {device.rawName || device.name}
                                        </Text>
                                        <Text style={styles.tabSubText}>
                                            {device.currentPlaceId && device.currentPlaceId !== 'null'
                                                ? device.currentPlaceId
                                                : 'Not assigned'}
                                        </Text>
                                    </TouchableOpacity>
                                );
                            })}
                        </ScrollView>
                        <View style={[styles.manualRow, {marginTop: 10}]}>
                            <TextInput
                                style={styles.manualInput}
                                placeholder="Place ID or name"
                                placeholderTextColor="#64748B"
                                value={devicePositionInput === 'null' ? '' : devicePositionInput}
                                onChangeText={setDevicePositionInput}
                            />
                            <TouchableOpacity
                                style={[styles.manualButton, isUpdatingPosition && {opacity: 0.6}]}
                                onPress={moveSelectedDevice}
                                disabled={isUpdatingPosition || !selectedDevice}
                            >
                                {isUpdatingPosition ? (
                                    <ActivityIndicator size="small" color="#0F172A"/>
                                ) : (
                                    <Text style={styles.manualButtonText}>SET DEVICE POSITION</Text>
                                )}
                            </TouchableOpacity>
                        </View>
                    </View>
                )}

                {environment.places.length === 0 && (
                    <View style={{padding: 20, alignItems: 'center', justifyContent: 'center'}}>
                        <ActivityIndicator size="large" color="#38BDF8"/>
                        <Text style={{color: '#94A3B8', marginTop: 10}}>Loading map and places...</Text>
                    </View>
                )}

                {/* MAIN GRID */}
                <View style={{flexDirection: isWideLayout ? 'row' : 'column', gap: 16, marginVertical: 15}}>
                    <LeafletMapView
                        environment={environment}
                        participants={participants}
                        showDevices={showDevices}
                        activeParticipantId={activeParticipantId}
                        routeParticipantId={routeParticipantId}
                        activeTourSteps={combinedMapSteps}
                        targetPlaceIds={activeTour?.targetPlaceIds}
                        isWideLayout={isWideLayout}
                        wideHeight={panelsHeight}
                    />

                    <View
                        style={{flex: 1, gap: 16, ...(isWideLayout && {alignSelf: 'flex-start'})}}
                        onLayout={isWideLayout ? (event) => {
                            setPanelsHeight(event.nativeEvent.layout.height);
                        } : undefined}
                    >
                        <LogicalPlacesPanel logicalPlaces={logicalPlaces} places={environment.places}/>

                        {/* PHYSICAL PLACES PANEL */}
                        <View style={styles.panelCard}>
                            <Text style={styles.panelTitle}>Physical Places</Text>
                            <ScrollView nestedScrollEnabled style={{maxHeight: 230}}>
                                {environment.places.map((place) => (
                                    <View key={place.id} style={styles.physicalCard}>
                                        <Text style={styles.physicalTitle}>{place.name || place.id}</Text>
                                        {place.attributes &&
                                            Object.entries(place.attributes)
                                                .filter(([attrKey, attrVal]) =>
                                                    attrKey !== 'tags' &&
                                                    attrVal !== null &&
                                                    attrVal !== undefined &&
                                                    attrVal !== 'null'
                                                )
                                                .map(([attrKey, attrVal]) => (
                                                    <View key={attrKey} style={styles.attributeRow}>
                                                        <Text style={styles.attrKey}>{attrKey}</Text>
                                                        <Text style={styles.attrVal}>{String(attrVal)}</Text>
                                                    </View>
                                                ))}
                                    </View>
                                ))}
                            </ScrollView>
                        </View>
                    </View>
                </View>

                {/* POI LIST */}
                {activeTour && (
                    <View style={{marginBottom: 20}}>
                        <POIList tourResult={activeTour} places={environment.places}/>
                    </View>
                )}

                {/* PARTICIPANT TABS */}
                <ScrollView horizontal showsHorizontalScrollIndicator={false} style={styles.selectorContainer}>
                    {selectableParticipants.map((p) => {
                        const isActive = p.id === activeParticipantId;
                        return (
                            <TouchableOpacity
                                key={p.id}
                                style={[styles.participantTab, isActive && styles.activeTab]}
                                onPress={() => setActiveParticipantId(p.id)}
                            >
                                <Text style={[styles.tabText, isActive && styles.activeTabText]}>👤 {p.name}</Text>
                                <Text style={styles.tabSubText}>
                                    Pos: {p.currentPlaceId && p.currentPlaceId !== 'null' ? p.currentPlaceId : 'Not assigned'}
                                </Text>
                            </TouchableOpacity>
                        );
                    })}
                </ScrollView>

                {/* PENDING ACTIONS */}
                <PendingActionsCard
                    pendingActions={pendingActions}
                    loadingActions={loadingActions}
                    actionError={actionError}
                    completingActionId={completingActionId}
                    onConfirm={handleConfirmAction}
                />

                {/* POSITION UPDATE PANEL */}
                <View style={styles.manualCard}>
                    <Text style={styles.manualTitle}>UPDATE PARTICIPANT POSITION</Text>
                    <View style={styles.manualRow}>
                        <TextInput
                            style={styles.manualInput}
                            placeholder="ID or Place Name (e.g., place1, place2)"
                            placeholderTextColor="#64748B"
                            value={positionInput === 'null' ? '' : positionInput}
                            onChangeText={setPositionInput}
                        />
                        <TouchableOpacity
                            style={[styles.manualButton, isUpdatingPosition && {opacity: 0.6}]}
                            onPress={handleManualMove}
                            disabled={isUpdatingPosition || !activeParticipantId}
                        >
                            {isUpdatingPosition ? (
                                <ActivityIndicator size="small" color="#0F172A"/>
                            ) : (
                                <Text style={styles.manualButtonText}>SET POSITION</Text>
                            )}
                        </TouchableOpacity>
                    </View>
                    <View style={styles.manualActionRow}>
                        <TouchableOpacity
                            style={styles.secondaryButton}
                            onPress={loadCurrentPosition}
                            disabled={isUpdatingPosition || !activeParticipantId}
                        >
                            <Text style={styles.secondaryButtonText}>LOAD CURRENT POSITION</Text>
                        </TouchableOpacity>
                    </View>
                    <Text style={[styles.manualTitle, {marginTop: 14}]}>UPDATE BY COORDINATES</Text>
                    <View style={styles.coordinateRow}>
                        <TextInput
                            style={styles.coordinateInput}
                            placeholder="Latitude"
                            placeholderTextColor="#64748B"
                            keyboardType="numeric"
                            value={latitudeInput}
                            onChangeText={setLatitudeInput}
                        />
                        <TextInput
                            style={styles.coordinateInput}
                            placeholder="Longitude"
                            placeholderTextColor="#64748B"
                            keyboardType="numeric"
                            value={longitudeInput}
                            onChangeText={setLongitudeInput}
                        />
                    </View>
                    <View style={styles.manualActionRow}>
                        <TouchableOpacity
                            style={styles.secondaryButton}
                            onPress={usePhoneGps}
                            disabled={!activeParticipantId}
                        >
                            <Text style={styles.secondaryButtonText}>USE PHONE GPS</Text>
                        </TouchableOpacity>
                        <TouchableOpacity
                            style={[styles.manualButton, isUpdatingPosition && {opacity: 0.6}]}
                            onPress={handleSetPositionFromCoordinates}
                            disabled={isUpdatingPosition || !activeParticipantId}
                        >
                            {isUpdatingPosition ? (
                                <ActivityIndicator size="small" color="#0F172A"/>
                            ) : (
                                <Text style={styles.manualButtonText}>SET BY COORDINATES</Text>
                            )}
                        </TouchableOpacity>
                    </View>
                </View>

                {/* ACTUAL POSITION */}
                <View style={styles.currentCard}>
                    <Text style={styles.badgeText}>ACTUAL POSITION</Text>
                    <Text style={styles.placeTitle}>
                        {isPlaceClosed(currentPlace) ? `⛔ ${currentPlace?.name || currentPlace?.id} (CLOSED)` : (currentPlace?.name || currentPlace?.id || 'Unknown Place')}
                    </Text>
                </View>

                {/* PLACE ATTRIBUTES SELECTION & EDITING */}
                {environment.places.length > 0 && (
                    <View style={{marginBottom: 20}}>
                        <Text style={{color: '#90CAF9', fontSize: 14, fontWeight: 'bold', marginBottom: 8}}>
                            Select Place to Edit:
                        </Text>

                        {/* Dropdown / Selector List for Places */}
                        <TouchableOpacity
                            style={{
                                backgroundColor: '#1E293B',
                                padding: 12,
                                borderRadius: 8,
                                borderWidth: 1,
                                borderColor: '#334155',
                                marginBottom: 12,
                                flexDirection: 'row',
                                justifyContent: 'space-between',
                                alignItems: 'center'
                            }}
                            onPress={() => setIsPlaceDropdownOpen(!isPlaceDropdownOpen)}
                        >
                            <Text style={{color: '#F8FAFC', fontWeight: 'bold', fontSize: 15}}>
                                📍 {selectedPlace?.name || selectedPlace?.id || 'Select a place...'}
                            </Text>
                            <Text style={{color: '#94A3B8'}}>{isPlaceDropdownOpen ? '▲' : '▼'}</Text>
                        </TouchableOpacity>

                        {/* Dropdown Options List */}
                        {isPlaceDropdownOpen && (
                            <View style={{
                                backgroundColor: '#0F172A',
                                borderRadius: 8,
                                borderWidth: 1,
                                borderColor: '#334155',
                                maxHeight: 200,
                                marginBottom: 16,
                            }}>
                                <ScrollView nestedScrollEnabled style={{maxHeight: 200}}>
                                    {environment.places.map((place) => (
                                        <TouchableOpacity
                                            key={place.id}
                                            style={{
                                                padding: 12,
                                                borderBottomWidth: 1,
                                                borderBottomColor: '#1E293B',
                                                backgroundColor: place.id === selectedPlace?.id ? '#1E293B' : 'transparent',
                                            }}
                                            onPress={() => handleSelectPlaceFromList(place.id)}
                                        >
                                            <Text style={{
                                                color: place.id === selectedPlace?.id ? '#38BDF8' : '#E2E8F0',
                                                fontWeight: place.id === selectedPlace?.id ? 'bold' : 'normal'
                                            }}>
                                                {place.name || place.id} {isPlaceClosed(place) ? '⛔' : ''}
                                            </Text>
                                        </TouchableOpacity>
                                    ))}
                                </ScrollView>
                            </View>
                        )}

                        {/* Attributes Editor Card Component */}
                        {selectedPlace && (
                            <>
                                {(() => {
                                    const {tags, ...filteredAttributes} = draftAttributes;
                                    return (
                                        <PlaceAttributesCard
                                            placeName={selectedPlace.name || selectedPlace.id}
                                            attributes={filteredAttributes}
                                            readOnly={isSavingAttributes}
                                            onAttributeChange={(key, value) => {
                                                if (!isEditingAttributes) {
                                                    editingOriginalAttributesRef.current = {...draftAttributes};
                                                }
                                                setIsEditingAttributes(true);
                                                setEditedAttributeKeys((previous) => new Set(previous).add(key));
                                                setDraftAttributes((prev) => ({
                                                    ...prev,
                                                    [key]: value,
                                                }));
                                            }}
                                        />
                                    );
                                })()}

                                <TouchableOpacity
                                    style={[
                                        styles.moveButton,
                                        {marginTop: 12, backgroundColor: '#38BDF8'},
                                        isSavingAttributes && {opacity: 0.6},
                                    ]}
                                    onPress={handleSaveAllAttributes}
                                    disabled={isSavingAttributes}
                                >
                                    {isSavingAttributes ? (
                                        <ActivityIndicator size="small" color="#0F172A"/>
                                    ) : (
                                        <Text style={[styles.moveButtonText, {color: '#0F172A'}]}>
                                            UPDATE ATTRIBUTES
                                        </Text>
                                    )}
                                </TouchableOpacity>
                            </>
                        )}
                    </View>
                )}

                {/* ADJACENT PLACES */}
                {adjacentPlaces.length > 0 && (
                    <View style={{marginBottom: 20}}>
                        <Text style={styles.sectionHeader}>MOVE TO ADJACENT PLACE</Text>
                        <View style={styles.adjacentList}>
                            {adjacentPlaces.map((adj) => {
                                const closed = isPlaceClosed(adj);
                                    return (
                                    <TouchableOpacity
                                        key={adj.id}
                                        style={[
                                            styles.adjacentCard,
                                            closed && {opacity: 0.6, backgroundColor: '#fef2f2', borderColor: '#ef4444'}
                                        ]}
                                        onPress={() => moveActiveParticipant(adj.id)}
                                        disabled={isUpdatingPosition}
                                    >
                                        <View>
                                            <Text style={[styles.adjacentName, closed && {color: '#b91c1c'}]}>
                                                {closed ? `⛔ ${adj.name || adj.id}` : (adj.name || adj.id)}
                                            </Text>
                                            <Text style={styles.adjacentSub}>
                                                {closed ? 'Closed / Inaccessible' : 'Adjacent Location'}
                                            </Text>
                                        </View>
                                        <View style={[styles.moveButton, closed && {backgroundColor: '#ef4444'}]}>
                                            <Text style={styles.moveButtonText}>
                                                {closed ? 'Closed ⛔' : 'Move Here ➔'}
                                            </Text>
                                        </View>
                                    </TouchableOpacity>
                                );
                            })}
                        </View>
                    </View>
                )}
            </ScrollView>

            {/* CUSTOM ALERT MODAL */}
            <Modal
                visible={alertModal.visible}
                transparent={true}
                animationType="fade"
                onRequestClose={() => setAlertModal((prev) => ({...prev, visible: false}))}
            >
                <View style={{
                    flex: 1,
                    backgroundColor: 'rgba(15, 23, 42, 0.75)',
                    justifyContent: 'center',
                    alignItems: 'center',
                    padding: 20,
                }}>
                    <View style={{
                        backgroundColor: '#1E293B',
                        borderRadius: 16,
                        padding: 24,
                        maxWidth: 400,
                        width: '100%',
                        borderWidth: 1,
                        borderColor: '#334155',
                        shadowColor: '#000',
                        shadowOffset: {width: 0, height: 4},
                        shadowOpacity: 0.3,
                        shadowRadius: 8,
                        elevation: 5,
                    }}>
                        <Text style={{fontSize: 18, fontWeight: 'bold', color: '#F8FAFC', marginBottom: 12}}>
                            {alertModal.title}
                        </Text>
                        <Text style={{fontSize: 14, color: '#94A3B8', marginBottom: 24, lineHeight: 20}}>
                            {alertModal.message}
                        </Text>
                        <View style={{flexDirection: 'row', justifyContent: 'flex-end'}}>
                            <TouchableOpacity
                                onPress={() => setAlertModal((prev) => ({...prev, visible: false}))}
                                style={{
                                    paddingVertical: 10,
                                    paddingHorizontal: 20,
                                    borderRadius: 8,
                                    backgroundColor: '#38BDF8',
                                }}
                            >
                                <Text style={{color: '#0F172A', fontWeight: 'bold'}}>OK</Text>
                            </TouchableOpacity>
                        </View>
                    </View>
                </View>
            </Modal>
        </View>
    );
};