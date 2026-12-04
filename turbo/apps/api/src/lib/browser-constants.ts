// Okou always asks Browser Use for its longest provider lifetime and manages
// reclamation itself through the idle lease, so a hard provider timeout can
// never cut a browser short while somebody is still using it.
export const BROWSER_PROVIDER_TIMEOUT_MINUTES = 240;
export const BROWSER_SCREEN_WIDTH = 1440;
export const BROWSER_INITIAL_SCREEN_HEIGHT = 900;
export const BROWSER_MIN_SCREEN_HEIGHT = 320;
export const BROWSER_MAX_SCREEN_HEIGHT = 3456;
