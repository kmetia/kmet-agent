(ns kmet.ui.tui.panel-dialog
  "A dock dialog wrapping a compiled panel ROOT whose input targets
   FOCUS-TARGET (the interactive child for focus and key routing)."
  (:require [kmet.tui.macros :refer [defcomponent]]
            [kmet.tui.protocols :as protocols]))

(defcomponent PanelDialog [root focus-target extra-dispose focused?-atom]
  (render [_this width] (protocols/render root width))
  (handle-input [_this data] (protocols/handle-input focus-target data))
  (invalidate [_this] (protocols/invalidate root))
  (dispose [_this]
    (protocols/dispose root)
    (when extra-dispose (extra-dispose))))

(extend-type PanelDialog
  protocols/IFocusable
  (focused [this] (protocols/focused (:focus-target this)))
  (set-focused! [this val]
    (reset! (:focused?-atom this) val)
    (protocols/set-focused! (:focus-target this) val)))
