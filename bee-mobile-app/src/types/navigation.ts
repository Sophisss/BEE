export interface PendingAction {
    id?: string;
    action?: string;
    message?: string;
    activityId?: string;
    type?: string;
    status?: string;
    selectionOptions?: { value: string; label: string }[];
}

export interface Participant {
    id: string;
    name: string;
    rawName?: string;
    type?: string;
    attributes: Record<string, any>;
    currentPlaceId: string;
    processActive?: boolean;
    positionFixed?: boolean;
}

export type RootStackParamList = {
    ParticipantSetup: undefined;
    Map: {
        participants: Participant[];
        activeParticipantId?: string;
    };
};