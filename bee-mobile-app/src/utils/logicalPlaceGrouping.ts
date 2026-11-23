import type { Place } from '../types/environment';

/**
 * Formats a value into a string representation, handling arrays and objects appropriately.
 * @param value - The value to format.
 * @returns A string representation of the value.
 */
export const formatValue = (value: unknown): string => {
    if (Array.isArray(value)) return value.map(formatValue).join(', ');
    if (value !== null && typeof value === 'object') return JSON.stringify(value) ?? String(value);
    return String(value);
};

/**
 * Checks if a value is considered to have a meaningful value.
 * @param value - The value to check.
 * @returns True if the value has a meaningful value, false otherwise.
 */
export const hasValue = (value: unknown): boolean =>
    value !== null && value !== undefined && value !== '' &&
    (!Array.isArray(value) || value.length > 0);

export interface PlaceGroup {
    value: string | null;
    places: Place[];
}

/**
 * Groups an array of places by a specified attribute, returning an array of PlaceGroup objects.
 * @param places - The array of places to group.
 * @param attribute - The attribute to group the places by.
 * @returns An array of PlaceGroup objects, each containing a value and the corresponding grouped places.
 */
export const groupPlacesByAttribute = (places: Place[], attribute: string): PlaceGroup[] => {
    const groups = new Map<string | null, Place[]>();

    places.forEach((place) => {
        const value = place.attributes?.[attribute];
        const key = hasValue(value) ? formatValue(value) : null;
        const group = groups.get(key) ?? [];
        group.push(place);
        groups.set(key, group);
    });

    return [...groups.entries()].map(([value, groupedPlaces]) => ({
        value,
        places: groupedPlaces,
    }));
};
