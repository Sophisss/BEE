import React from 'react';
import { View, Text, ActivityIndicator, StyleSheet, TouchableOpacity } from 'react-native';
import { PendingAction } from '../types/navigation';
import { styles } from '../screens/MapScreen.styles';

/**
 * Props definition for the PendingActionsCard component.
 */
interface PendingActionsCardProps {
    pendingActions: PendingAction[];
    loadingActions: boolean;
    actionError: string | null;
    completingActionId: string | null;
    onConfirm: (taskId: string) => void;
}

/**
 * Component that displays a list of pending actions or tasks for the active participant.
 */
export const PendingActionsCard: React.FC<PendingActionsCardProps> = ({
                                                                          pendingActions,
                                                                          loadingActions,
                                                                          actionError,
                                                                          completingActionId,
                                                                          onConfirm,
                                                                      }) => {
    return (
        <View style={styles.actionsCard}>
            <View style={styles.actionsHeader}>
                <Text style={styles.actionsTitle}>PENDING ACTIONS</Text>
                {loadingActions && <ActivityIndicator size="small" color="#38BDF8" />}
            </View>

            {actionError && <Text style={localStyles.errorText}>⚠️ {actionError}</Text>}
            {pendingActions.length > 0 ? (
                <View style={styles.actionsList}>
                    {pendingActions.map((act, index) => {
                        const taskId = act.id;
                        // Generate a unique fallback key to prevent React key collision issues
                        const uniqueKey = act.activityId
                            ? `${act.activityId}-${index}`
                            : `${act.action || 'act'}-${index}`;

                        return (
                            <View key={uniqueKey} style={styles.actionItem}>
                                <Text style={localStyles.typeText}>
                                    {(act.type || 'task').toUpperCase()}
                                </Text>
                                <Text style={styles.actionName}>
                                    {act.message || `Execute action: ${act.action || 'unknown'}`}
                                </Text>
                                {act.type === 'confirmation' && taskId && (
                                    <TouchableOpacity
                                        style={[localStyles.confirmButton, completingActionId && localStyles.disabled]}
                                        disabled={completingActionId !== null}
                                        onPress={() => onConfirm(taskId)}
                                        accessibilityRole="button"
                                        accessibilityLabel={act.message || 'Confirm task'}
                                    >
                                        <Text style={localStyles.confirmText}>
                                            {completingActionId === act.id ? 'Confirming...' : (act.message || 'Confirm')}
                                        </Text>
                                    </TouchableOpacity>
                                )}
                            </View>
                        );
                    })}
                </View>
            ) : (
                <Text style={styles.emptyActionsText}>
                    No pending actions for this participant.
                </Text>
            )}
        </View>
    );
};

/**
 * Local fallback styles for components specific to this card (e.g., error formatting).
 */
const localStyles = StyleSheet.create({
    errorText: {
        color: '#F87171',
        fontSize: 13,
    },
    typeText: {
        color: '#38BDF8',
        fontSize: 10,
        fontWeight: '700',
        marginBottom: 2,
    },
    confirmButton: {
        alignSelf: 'flex-start',
        backgroundColor: '#0369A1',
        paddingHorizontal: 14,
        paddingVertical: 8,
        borderRadius: 6,
        marginTop: 8,
    },
    confirmText: { color: '#FFFFFF', fontWeight: '600' },
    disabled: { opacity: 0.6 },
});