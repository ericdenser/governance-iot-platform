// Read from the page, not from import.meta.env: the container writes it at startup (spa-config.sh).
// Under "npm run dev" without the variable, Vite leaves its own %NAME% there.
export const cartoApiKey = (): string => {
  const key = document.querySelector<HTMLMetaElement>('meta[name="carto-api-key"]')?.content ?? ''
  return key.startsWith('%') ? '' : key
}
