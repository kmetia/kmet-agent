(ns kmet.app.test-client-stream
  "The client receive side both transports share: a bounded record ring, a
   bounded listener lane with a visible gap, replay-on-subscribe and reset-gap
   adoption."
  (:require [clojure.test :refer [deftest is testing]]
            [kmet.app.client.stream :as stream]))

(defn- state
  "A client state atom with the keys the stream owns."
  ([] (stream/state {}))
  ([capacity] (stream/state {} capacity)))

(deftest test-the-record-ring-is-bounded
  (let [s (state)]
    (dotimes [i (inc stream/max-records)]
      (stream/deliver! s {:type :event :n i}))
    (is (= stream/max-records (count (:records @s))))
    (is (= 1 (:n (first (:records @s))))
        "the oldest records are dropped first")
    (is (= stream/max-records (:n (last (:records @s)))))))

(deftest test-a-replaying-subscriber-sees-the-ring-before-live-records
  (let [s (state)
        seen (atom [])]
    (stream/deliver! s {:type :event :n 1})
    (stream/deliver! s {:type :event :n 2})
    (stream/subscribe! s "late" #(swap! seen conj %) true)
    (is (= [1 2] (mapv :n @seen))
        "the late subscriber receives the ring first")
    (stream/deliver! s {:type :event :n 3})
    (stream/close! s)
    (stream/listen! s)
    (is (= [1 2 3] (mapv :n @seen))
        "live records follow the replay in order")))

(deftest test-a-live-record-during-replay-is-not-lost
  (let [s (state)
        started (promise)
        release (promise)
        seen (atom [])]
    (stream/deliver! s {:type :event :n 1})
    (let [listening (future (stream/listen! s))
          subscribing (future
                        (stream/subscribe!
                         s "late"
                         (fn [record]
                           (swap! seen conj (:n record))
                           (when (= 1 (:n record))
                             (deliver started true)
                             @release))
                         true))]
      @started
      (stream/deliver! s {:type :event :n 2})
      (deliver release true)
      @subscribing
      (stream/close! s)
      @listening
      (is (= [1 2] @seen)
          "a record delivered during replay is neither lost nor repeated"))))

(deftest test-a-replayed-record-is-not-delivered-twice
  (let [s (state)
        existing (atom [])
        late (atom [])]
    (stream/subscribe! s "existing" #(swap! existing conj %))
    (stream/deliver! s {:type :event :n 1})
    ;; the record is now in both the ring and the existing listener's lane
    (stream/subscribe! s "late" #(swap! late conj %) true)
    (is (= [1] (mapv :n @late))
        "the replay delivers the ring once")
    (stream/close! s)
    (stream/listen! s)
    (is (= [1] (mapv :n @late))
        "the queued pre-install copy is not delivered again")
    (is (= [1] (mapv :n @existing))
        "the existing listener still receives the queued record")))

(deftest test-a-slow-listener-sees-a-gap
  (let [s (state 2)
        seen (atom [])]
    (swap! s assoc :session "s1")
    (stream/subscribe! s "slow" #(swap! seen conj %))
    (dotimes [i 5]
      (stream/deliver! s {:type :event :n i}))
    (stream/close! s)
    (stream/listen! s)
    (let [[gap & rest] @seen]
      (is (= {:type :stream-gap :dropped 3 :session "s1"} gap)
          "the lane reports what it dropped, with the session it belongs to")
      (is (= [3 4] (mapv :n rest))
          "the records that survived follow the gap"))))

(deftest test-a-throwing-listener-does-not-stop-the-lane
  (let [s (state)
        seen (atom [])]
    (stream/subscribe! s "bad" (fn [_] (throw (ex-info "boom" {}))))
    (stream/subscribe! s "good" #(swap! seen conj %))
    (stream/deliver! s {:type :event :n 1})
    (stream/close! s)
    (stream/listen! s)
    (is (= [1] (mapv :n @seen))
        "one listener's failure is not another listener's loss")))

(deftest test-a-reset-gap-adopts-the-new-session
  (let [s (state)]
    (swap! s assoc :session "old")
    (stream/deliver! s {:type :event :n 1})
    (testing "a transport gap changes nothing"
      (stream/adopt-gap! s {:type :stream-gap :dropped 2 :session "other"})
      (is (= "old" (:session @s)))
      (is (= [1] (mapv :n (:records @s)))))
    (testing "a reset gap is a session move and clears the ring"
      (stream/adopt-gap! s {:type :stream-gap :dropped 0 :reset? true
                            :session "new"})
      (is (= "new" (:session @s)))
      (is (empty? (:records @s))
          "a later replay listener cannot see the previous session's records"))
    (testing "an explicit attachment reset clears the ring too"
      (stream/deliver! s {:type :event :n 2})
      (stream/reset-session! s)
      (is (empty? (:records @s))))))

(deftest test-a-refused-attach-restores-the-previous-snapshot
  (let [s (state)]
    (stream/deliver! s {:type :event :n 1})
    (stream/reset-session! s)
    (is (empty? (:records @s)))
    (stream/restore-session! s {:session "s1" :records [{:type :event :n 1}]})
    (is (= "s1" (:session @s)))
    (is (= [1] (mapv :n (:records @s))))))
