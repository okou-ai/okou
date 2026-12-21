export async function downloadArchive(url: string): Promise<Buffer> {
  const response = await fetch(url);
  if (!response.ok) {
    throw new Error(`Resource archive download failed: ${response.status}`);
  }
  return Buffer.from(await response.arrayBuffer());
}
