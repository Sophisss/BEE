import { Participant } from '../types/navigation';

/**
 * Returns the device type of a participant if it is a sensor or actuator, otherwise returns null.
 * @param participant The participant object to check.
 * @returns 'sensor' | 'actuator' | null
 */
export function getDeviceType(participant: Participant): 'sensor' | 'actuator' | null {
    const type = String(participant.type || participant.attributes?.type || participant.attributes?.Type || '')
        .trim().toLowerCase();
    return type === 'sensor' || type === 'actuator' ? type : null;
}

/**
 * Checks if a participant is a device (sensor or actuator).
 * @param participant The participant object to check.
 * @returns true if the participant is a device, false otherwise.
 */
export function isDeviceParticipant(participant: Participant): boolean {
    return getDeviceType(participant) !== null;
}

/**
 * Groups participants by their current place ID, filtering out non-device participants and those with invalid place IDs.
 * @param participants The array of participant objects to group.
 * @returns A Map where the keys are place IDs and the values are arrays of participants in that place.
 */
export function groupDevicesByPlace(participants: Participant[]): Map<string, Participant[]> {
    const groups = new Map<string, Participant[]>();
    for (const participant of participants) {
        const place = participant.currentPlaceId;
        if (!isDeviceParticipant(participant) || participant.processActive !== true
            || !place || place === 'null' || place === 'Unknown') continue;
        const group = groups.get(place) || [];
        group.push(participant);
        groups.set(place, group);
    }
    return groups;
}
