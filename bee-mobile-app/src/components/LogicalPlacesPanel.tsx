import React, { useState } from 'react';
import { View, Text, TouchableOpacity, ScrollView } from 'react-native';
import { Picker } from '@react-native-picker/picker';
import { Place } from '../types/environment';
import { styles } from '../screens/MapScreen.styles';
import { formatValue, groupPlacesByAttribute, hasValue } from '../utils/logicalPlaceGrouping';

interface LogicalPlacesPanelProps {
    logicalPlaces: Record<string, string[]>;
    places: Place[];
}

const formatLabel = (label: string): string => label.replace(/[_-]+/g, ' ');

const LogicalItem: React.FC<{ place: Place }> = ({ place }) => {
    const [isDetailsOpen, setIsDetailsOpen] = useState(false);
    const attributes = Object.entries(place.attributes ?? {})
        .filter(([, value]) => hasValue(value));
    const tags = place.attributes?.tags;

    return (
        <View style={styles.logicalItem}>
            <TouchableOpacity
                onPress={() => setIsDetailsOpen((open) => !open)}
                activeOpacity={0.7}
                accessibilityRole="button"
                accessibilityLabel={`${place.name || place.id}, ${isDetailsOpen ? 'hide' : 'show'} details`}
                accessibilityState={{ expanded: isDetailsOpen }}
            >
                <View style={styles.logicalItemHeading}>
                    <Text style={styles.logicalItemName}>{place.name || place.id}</Text>
                    <Text style={styles.logicalDetailsToggle}>
                        {isDetailsOpen ? 'Hide details ▴' : 'Details ▾'}
                    </Text>
                </View>
                {hasValue(tags) && (
                    <Text style={styles.logicalItemAttribute}>{formatValue(tags)}</Text>
                )}
            </TouchableOpacity>

            {isDetailsOpen && (
                <View style={styles.logicalItemDetails}>
                    {attributes.length > 0 ? attributes.map(([attribute, value]) => (
                        <View key={attribute} style={styles.logicalItemAttributeRow}>
                            <Text style={styles.logicalItemAttributeKey}>{formatLabel(attribute)}</Text>
                            <Text style={styles.logicalItemAttributeValue}>{formatValue(value)}</Text>
                        </View>
                    )) : (
                        <Text style={styles.emptyText}>No details available</Text>
                    )}
                </View>
            )}
        </View>
    );
};

const GroupedPlaces: React.FC<{
    places: Place[];
    attributes: string[];
    level?: number;
}> = ({ places, attributes, level = 0 }) => {
    if (level >= attributes.length) {
        return <>{places.map((place) => <LogicalItem key={place.id} place={place} />)}</>;
    }

    const attribute = attributes[level];
    return (
        <>
            {groupPlacesByAttribute(places, attribute).map((group) => (
                <View key={group.value === null ? 'missing' : `value:${group.value}`}>
                    <Text style={styles.logicalGroupTitle}>
                        {formatLabel(attribute)}: {group.value ?? 'Not specified'} ({group.places.length})
                    </Text>
                    <View style={styles.logicalGroupChildren}>
                        <GroupedPlaces places={group.places} attributes={attributes} level={level + 1} />
                    </View>
                </View>
            ))}
        </>
    );
};

const AccordionCategory: React.FC<{
    category: string;
    placeIds: string[];
    places: Place[];
    isOpen: boolean;
    onToggle: () => void;
}> = ({ category, placeIds, places, isOpen, onToggle }) => {
    const [groupBy, setGroupBy] = useState<string[]>([]);
    const placesById = new Map(places.map((place) => [place.id, place]));
    const members = placeIds.map((id) => placesById.get(id) ?? {
        id,
        name: id,
        coordinates: [],
    });
    const attributeNames = [...new Set(members.flatMap((place) =>
        Object.entries(place.attributes ?? {})
            .filter(([, value]) => hasValue(value))
            .map(([attribute]) => attribute)
    ))].sort((a, b) => a.localeCompare(b));
    const selectedAttributes = groupBy.filter((attribute) => attributeNames.includes(attribute));
    const availableAttributes = attributeNames.filter((attribute) => !selectedAttributes.includes(attribute));

    return (
        <View style={styles.accordionContainer}>
            <TouchableOpacity
                style={styles.accordionHeader}
                onPress={onToggle}
                activeOpacity={0.7}
                accessibilityRole="button"
                accessibilityState={{ expanded: isOpen }}
            >
                <View style={styles.accordionHeading}>
                    <Text style={styles.accordionTitle}>{isOpen ? '▾' : '▸'}  {category}</Text>
                    <Text style={styles.logicalCount}>
                        {placeIds.length} {placeIds.length === 1 ? 'place' : 'places'}
                    </Text>
                </View>
            </TouchableOpacity>

            {isOpen && (
                <View style={styles.accordionContent}>
                    {members.length === 0 ? (
                        <Text style={styles.emptyText}>No places in this group</Text>
                    ) : (
                        <>
                            {selectedAttributes.length > 0 && (
                                <View style={styles.logicalSelectedAttributes}>
                                    {selectedAttributes.map((attribute, index) => (
                                        <TouchableOpacity
                                            key={attribute}
                                            style={styles.logicalAttributeChip}
                                            onPress={() => setGroupBy((current) =>
                                                current.filter((item) => item !== attribute))}
                                            accessibilityRole="button"
                                            accessibilityLabel={`Remove grouping by ${formatLabel(attribute)}`}
                                        >
                                            <Text style={styles.logicalAttributeChipText}>
                                                {index + 1}. {formatLabel(attribute)} ×
                                            </Text>
                                        </TouchableOpacity>
                                    ))}
                                </View>
                            )}
                            {availableAttributes.length > 0 && (
                                <View style={styles.logicalGroupBy}>
                                    <Text style={styles.logicalGroupByLabel}>
                                        {selectedAttributes.length ? 'Then by' : 'Group by'}
                                    </Text>
                                    <View style={styles.logicalPickerContainer}>
                                        <Picker
                                            selectedValue=""
                                            onValueChange={(value: string) => {
                                                if (value) {
                                                    setGroupBy((current) =>
                                                        current.includes(value) ? current : [...current, value]);
                                                }
                                            }}
                                            accessibilityLabel={`Add grouping attribute for ${category}`}
                                            style={styles.logicalPicker}
                                        >
                                            <Picker.Item label="Select attribute" value="" />
                                            {availableAttributes.map((attribute) => (
                                                <Picker.Item
                                                    key={attribute}
                                                    label={formatLabel(attribute)}
                                                    value={attribute}
                                                />
                                            ))}
                                        </Picker>
                                    </View>
                                </View>
                            )}
                            <GroupedPlaces places={members} attributes={selectedAttributes} />
                        </>
                    )}
                </View>
            )}
        </View>
    );
};

export const LogicalPlacesPanel: React.FC<LogicalPlacesPanelProps> = ({ logicalPlaces, places }) => {
    const [openCategories, setOpenCategories] = useState<Record<string, boolean>>({});

    const toggleCategory = (category: string) => {
        setOpenCategories((prev) => ({
            ...prev,
            [category]: !prev[category],
        }));
    };

    const hasLogicalPlaces = Object.keys(logicalPlaces).length > 0;

    return (
        <View style={styles.panelCard}>
            <Text style={styles.panelTitle}>Logical Places</Text>
            <ScrollView nestedScrollEnabled style={{ maxHeight: 360 }}>
                {hasLogicalPlaces ? (
                    Object.entries(logicalPlaces).map(([category, placeIds]) => (
                        <AccordionCategory
                            key={category}
                            category={category}
                            placeIds={placeIds}
                            places={places}
                            isOpen={openCategories[category]}
                            onToggle={() => toggleCategory(category)}
                        />
                    ))
                ) : (
                    <Text style={styles.emptyText}>No logical places loaded</Text>
                )}
            </ScrollView>
        </View>
    );
};
