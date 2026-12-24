const context = document.modelContext;
if (typeof context?.registerTool === "function") {
  const ready = import("./webmcp-dialogs.js").then(({ register }) => register(context));
  if (typeof context.waitForToolsUntil === "function") {
    context.waitForToolsUntil(ready);
  } else if (typeof context.getTools === "function") {
    const getTools = context.getTools.bind(context);
    try {
      Object.defineProperty(context, "getTools", {
        configurable: true,
        writable: true,
        value: async () => {
          await ready;
          return getTools();
        },
      });
    } catch {
      // Ignore if host modelContext does not permit shadowing getTools.
    }
  }
  await ready;
}
