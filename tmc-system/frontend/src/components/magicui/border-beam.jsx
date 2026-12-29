export function BorderBeam({ duration = 4 }) {
  return <span aria-hidden className="magic-beam" style={{ animationDuration: `${duration}s` }} />;
}
