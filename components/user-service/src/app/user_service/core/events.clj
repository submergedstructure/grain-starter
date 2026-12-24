(ns app.user-service.core.events
  (:require [ai.obney.grain.event-store-v3.interface :refer [defevent]]
            [app.user-service.interface.schemas :as s]))

(defevent :user/authenticated "A user signed in with a verified email address." {:schema s/authenticated-event})
(defevent :user/deactivated "The account was disabled by an operator." {:schema s/identity-fields})
(defevent :user/logged-out "All current sessions were revoked." {:schema s/identity-fields})
(defevent :user/deleted "The user permanently deleted their account." {:schema s/deleted-event})

(def types #{:user/authenticated :user/deactivated :user/logged-out :user/deleted})
