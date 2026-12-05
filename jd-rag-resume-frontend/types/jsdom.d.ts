declare module "jsdom" {
  import type { Context } from "node:vm";

  export interface ConstructorOptions {
    url?: string;
    referrer?: string;
    contentType?: string;
    includeNodeLocations?: boolean;
    pretendToBeVisual?: boolean;
    runScripts?: "dangerously" | "outside-only";
    resources?: "usable" | unknown;
  }

  export type DOMWindow = Window & typeof globalThis;

  export class JSDOM {
    constructor(html?: string | Buffer | ArrayBufferView, options?: ConstructorOptions);
    readonly window: DOMWindow;
    serialize(): string;
    getInternalVMContext(): Context;
    reconfigure(settings: { url?: string; windowTop?: DOMWindow }): void;
  }
}
