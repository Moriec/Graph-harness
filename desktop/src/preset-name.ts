type NamedPreset = { id: string; name: string };

export function presetDisplayName(name: string, id: string, presets: NamedPreset[]) {
  const duplicates = presets.filter(preset => preset.name === name && preset.id !== id);
  if (!duplicates.length) return name;
  const short = id.slice(0, 8);
  const suffix = duplicates.some(preset => preset.id.startsWith(short)) ? id : short;
  return `${name} · ${suffix}`;
}
