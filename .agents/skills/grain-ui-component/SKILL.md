---
name: grain-ui-component
description: Build reusable Grain Datastar components with scoped signals and checked bindings.
---

# Grain UI components

Follow [Grain Starter’s UI component selection rule](../../../AGENTS.md#ui-components) before designing an interaction.

Return Hiccup and let the enclosing view compile the whole tree. Bind local
state with `with-signals` and pass the handle to child components that share it.

```clojure
(require '[ai.obney.grain.datastar.ui :as ui])

(defn edit-name-dialog [id]
  (ui/with-signals [draft {:init ""}]
    [:sb-modal {:id id :heading "Edit name"}
     [:label "Name" [:input {:bind/value draft}]]
     [:button {:type "button" :slot "footer" :data-sb-close "cancel"} "Cancel"]]))
```

Each `with-signals` body returns one element vector. Render two instances together
with `ui/hiccup` to check independent state. Use `:stable? true` with an explicit
`:name` only for state shared across independent patches. [Signal scoping](https://github.com/jamiepratt/grain/blob/f16307eec09f4216b3affbc309db91186df323ba/docs/datastar-ui.md#signals)
