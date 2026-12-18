export function parseDirectories(text: string) {
  const paths = text
    .split(/\r?\n/)
    .map((line) => line.trim().replaceAll('\\', '/'))
    .filter(Boolean);
  if (
    !paths.length ||
    paths.some(
      (path) =>
        path.includes(':') ||
        path.includes('\0') ||
        path.split('/').some((part) => !part || part === '.' || part === '..' || /[. ]$/.test(part)),
    )
  ) {
    return null;
  }
  return [...new Set(paths)];
}
