export enum Level {
  Debug = "debug",
  Info = "info",
  Warn = "warn",
  Error = "error",
}

const LOG_LEVEL_PRIORITY: Readonly<Record<Level, number>> = {
  [Level.Debug]: 0,
  [Level.Info]: 1,
  [Level.Warn]: 2,
  [Level.Error]: 3,
};

interface ConsoleLogger {
  readonly debug: typeof console.log;
  readonly info: typeof console.info;
  readonly warn: typeof console.warn;
  readonly warnGroup: typeof console.group;
  readonly warnGroupEnd: typeof console.groupEnd;
  readonly error: typeof console.error;
  readonly shouldLog: (level: Level) => boolean;
  level: Level;
}

type ErrorHandler = (loggerName: string, args: unknown[]) => void;

class LoggerRegistry {
  private store: Partial<Record<string, ConsoleLogger>> = {};
  private errorHandler: ErrorHandler | null = null;

  get(name: string): ConsoleLogger | undefined {
    return this.store[name];
  }

  set(name: string, instance: ConsoleLogger): void {
    this.store[name] = instance;
  }

  setErrorHandler(handler: ErrorHandler): void {
    this.errorHandler = handler;
  }

  getErrorHandler(): ErrorHandler | null {
    return this.errorHandler;
  }

  reset(): void {
    for (const key of Object.keys(this.store)) {
      const inst = this.store[key];
      if (inst) {
        inst.level = Level.Info;
      }
    }
    this.errorHandler = null;
  }

  getAll(): Partial<Record<string, ConsoleLogger>> {
    return this.store;
  }
}

const loggerRegistry = new LoggerRegistry();

export function setLogErrorHandler(handler: ErrorHandler): void {
  loggerRegistry.setErrorHandler(handler);
}

/**
 * Create a logger instance with the given name.
 * @param name Logger name used for filtering and prefixing
 * @returns Logger instance
 */
export function logger(name: string): ConsoleLogger {
  const existing = loggerRegistry.get(name);
  if (existing) {
    return existing;
  }

  const loggerInstance: ConsoleLogger = {
    level: Level.Info,
    shouldLog(level: Level): boolean {
      return (
        LOG_LEVEL_PRIORITY[level] >= LOG_LEVEL_PRIORITY[loggerInstance.level]
      );
    },
    debug: wrapMethod((...args: unknown[]) => {
      console.log(...args);
    }, Level.Debug),
    info: wrapMethod((...args: unknown[]) => {
      console.info(...args);
    }, Level.Info),
    warn: wrapMethod((...args: unknown[]) => {
      console.warn(...args);
    }, Level.Warn),
    warnGroup: wrapMethod((...args: unknown[]) => {
      console.group(...args);
    }, Level.Warn),
    warnGroupEnd: wrapMethod(() => {
      console.groupEnd();
    }, Level.Warn),
    error: wrapMethod((...args: unknown[]) => {
      console.error(...args);
    }, Level.Error),
  };

  function wrapMethod<ARGS extends unknown[]>(
    method: (...args: ARGS) => void,
    level: Level,
  ): (...args: ARGS) => void {
    return function (...args: ARGS) {
      if (!loggerInstance.shouldLog(level)) {
        return;
      }

      const errorHandler = loggerRegistry.getErrorHandler();
      if (level === Level.Error && errorHandler) {
        errorHandler(name, [...args]);
      }

      if (args.length > 0) {
        args = [`[${level.toUpperCase()[0]}][${name}]`, ...args] as ARGS;
      }
      method(...args);
    };
  }

  loggerRegistry.set(name, loggerInstance);

  return loggerInstance;
}

export function resetLoggerForTest() {
  loggerRegistry.reset();
}

export function getLoggers(): Partial<Record<string, ConsoleLogger>> {
  return loggerRegistry.getAll();
}
