import { apiRequest } from "./lib/api";
import { installExtensionBridge } from "./extension-bridge-core";

export function installResumeLensExtensionBridge(target: Window = window) {
  return installExtensionBridge(target, apiRequest);
}
