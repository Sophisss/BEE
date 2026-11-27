import type { Place } from '../types/environment';

export interface TourResult {
    targetPlaceIds: string[];
    navigationPath: string[];
}

export interface TourStep {
    placeId: string;
    order: number;
    label?: string;
}

/**
 * Represents the result of comparing the previous and updated tour results, including whether the position has changed,
 * any closed or reopened places, and whether an update is needed.
 */
export interface TourUpdate {
    positionChanged: boolean;
    closedPlaceId?: string;
    reopenedPlaceId?: string;
    shouldUpdate: boolean;
}

/**
 * Determines whether the tour has changed based on the previous and updated tour results, as well as the previous and current positions and unavailable places.
 * @param previousTour the previous tour result
 * @param updatedTour the updated tour result
 * @param previousPosition the previous position
 * @param currentPosition the current position
 * @param previousUnavailable the set of previously unavailable places
 * @param currentUnavailable the set of currently unavailable places
 */
export const getTourUpdate = (
    previousTour: TourResult | null,
    updatedTour: TourResult,
    previousPosition: string | undefined,
    currentPosition: string | undefined,
    previousUnavailable: Set<string> | null,
    currentUnavailable: Set<string>
): TourUpdate => {
    const positionChanged = !!currentPosition && currentPosition !== 'null'
        && previousPosition !== currentPosition;
    const previousRoute = new Set([
        ...(previousTour?.navigationPath || []),
        ...(previousTour?.targetPlaceIds || []),
    ]);
    const closedPlaceId = previousUnavailable
        ? Array.from(currentUnavailable).find((id) => !previousUnavailable.has(id) && previousRoute.has(id))
        : undefined;
    const reopenedPlaceId = previousUnavailable
        ? Array.from(previousUnavailable).find((id) =>
            !currentUnavailable.has(id)
                && (updatedTour.navigationPath.includes(id) || updatedTour.targetPlaceIds.includes(id)))
        : undefined;

    return {
        positionChanged,
        closedPlaceId,
        reopenedPlaceId,
        shouldUpdate: !previousTour || positionChanged || !!closedPlaceId || !!reopenedPlaceId,
    };
};

/**
 * Converts calculated tour results into the step format required by the Leaflet Map component.
 */
export const buildTourStepsForMap = (
    tourResult: TourResult,
    places: Place[]
): TourStep[] => {
    return tourResult.navigationPath.map((placeId, index) => {
        const place = places.find((p) => p.id === placeId);
        return {
            placeId,
            order: index + 1,
            label: place?.name || `Step ${index + 1}`,
        };
    });
};