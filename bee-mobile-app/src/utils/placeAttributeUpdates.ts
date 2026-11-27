const normalizeAttributeValue = (value: unknown): unknown => {
    if (value === 'true') return true;
    if (value === 'false') return false;
    if (typeof value === 'string' && value.trim() !== '' && !isNaN(Number(value))) {
        return Number(value);
    }
    return value;
};

export const getChangedPlaceAttributes = (
    original: Record<string, unknown>,
    draft: Record<string, unknown>,
    editedKeys: ReadonlySet<string>
): Record<string, unknown> => {
    const changed: Record<string, unknown> = {};
    for (const key of editedKeys) {
        const value = normalizeAttributeValue(draft[key]);
        const initialValue = normalizeAttributeValue(original[key]);
        if (JSON.stringify(value) !== JSON.stringify(initialValue)) {
            changed[key] = value;
        }
    }
    return changed;
};
