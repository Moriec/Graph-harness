type NamedPreset = { id: string; name: string };

export function presetDisplayName(name: string, id: string, presets: NamedPreset[]) {
  const matches = presets.filter(preset => preset.name === name);
  const index = matches.findIndex(preset => preset.id === id);
  if (!matches.length || (matches.length === 1 && index === 0)) return name;
  return name + ' · ' + (index < 0 ? 'из истории' : index + 1);
}
