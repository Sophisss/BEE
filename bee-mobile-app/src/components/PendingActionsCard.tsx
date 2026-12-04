import React, { useState } from 'react';
import { View, Text, ActivityIndicator, Platform, StyleSheet, TouchableOpacity } from 'react-native';
import type { TextStyle } from 'react-native';
import { Picker } from '@react-native-picker/picker';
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
    onConfirm: (taskId: string, selectedValue?: string) => void;
}

const webPickerStyle: TextStyle & { appearance: 'none' } = { appearance: 'none' };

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
    const [selections, setSelections] = useState<Record<string, string>>({});
    const [focusedPickerId, setFocusedPickerId] = useState<string | null>(null);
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
                                {taskId && act.selectionOptions && (
                                    <View style={[
                                        localStyles.pickerContainer,
                                        focusedPickerId === taskId && localStyles.pickerFocused,
                                    ]}>
                                        <Picker
                                            selectedValue={selections[taskId] ?? ''}
                                            onValueChange={(value: string) =>
                                                setSelections(previous => ({ ...previous, [taskId]: value }))}
                                            onFocus={() => setFocusedPickerId(taskId)}
                                            onBlur={() => setFocusedPickerId(previous =>
                                                previous === taskId ? null : previous)}
                                            accessibilityLabel="Select a value for the pending action"
                                            dropdownIconColor="#CBD5E1"
                                            style={[localStyles.picker, Platform.OS === 'web' && webPickerStyle]}
                                        >
                                            <Picker.Item label="Select a value" value="" />
                                            {act.selectionOptions.map(option => (
                                                <Picker.Item key={option.value} label={option.label} value={option.value} />
                                            ))}
                                        </Picker>
                                        {Platform.OS === 'web' && (
                                            <View style={localStyles.pickerArrow} accessible={false} />
                                        )}
                                    </View>
                                )}
                                {act.selectionOptions?.length === 0 && (
                                    <Text style={localStyles.errorText}>No options available.</Text>
                                )}
                                {act.type === 'confirmation' && taskId && (
                                    <TouchableOpacity
                                        style={[localStyles.confirmButton,
                                            (completingActionId !== null || (act.selectionOptions
                                                && !act.selectionOptions.some(option => option.value === selections[taskId])))
                                                && localStyles.disabled]}
                                        disabled={completingActionId !== null || (act.selectionOptions !== undefined
                                            && !act.selectionOptions.some(option => option.value === selections[taskId]))}
                                        onPress={() => onConfirm(taskId, selections[taskId])}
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
    pickerContainer: {
        marginTop: 8,
        width: '100%',
        maxWidth: 240,
        minHeight: 34,
        borderWidth: 1,
        borderColor: '#334155',
        borderRadius: 8,
        backgroundColor: '#0F172A',
        overflow: 'hidden',
    },
    picker: {
        width: '100%',
        minHeight: 34,
        color: '#FFFFFF',
        backgroundColor: '#0F172A',
        paddingHorizontal: 16,
        paddingRight: 36,
        borderWidth: 0,
        borderRadius: 8,
        fontSize: 14,
    },
    pickerFocused: { borderColor: '#38BDF8' },
    pickerArrow: {
        position: 'absolute',
        right: 16,
        top: '50%',
        width: 7,
        height: 7,
        borderRightWidth: 1.5,
        borderBottomWidth: 1.5,
        borderColor: '#CBD5E1',
        pointerEvents: 'none',
        transform: [{ translateY: -5 }, { rotate: '45deg' }],
    },
    disabled: { opacity: 0.6 },
});