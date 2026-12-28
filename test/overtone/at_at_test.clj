(ns overtone.at-at-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [overtone.at-at :as at])
  (:import
   (java.util.concurrent CountDownLatch ScheduledThreadPoolExecutor TimeUnit)))

(def ^:dynamic *pool* nil)

(use-fixtures :each
  (fn [t]
    (binding [*pool* (at/mk-pool :cpu-count 2)]
      (try
        (t)
        (finally
          (at/shutdown-pool! @(:pool-atom *pool*) :kill))))))

(defn- eventually
  "Poll pred for up to two seconds, returning its first truthy value."
  [pred]
  (let [deadline (+ (System/currentTimeMillis) 2000)]
    (loop []
      (or (pred)
          (when (< (System/currentTimeMillis) deadline)
            (Thread/sleep 5)
            (recur))))))

(defn- queue-size []
  (let [^ScheduledThreadPoolExecutor executor (:thread-pool @(:pool-atom *pool*))]
    (.size (.getQueue executor))))

(deftest one-shot-jobs-test
  (let [after (promise)
        at    (promise)
        job   (at/after 10 #(deliver after :ran) *pool*)]
    (at/at (+ (at/now) 10) #(deliver at :ran) *pool*)
    (is (= :ran (deref after 2000 :timeout)))
    (is (= :ran (deref at 2000 :timeout)))
    (is (eventually #(empty? (at/scheduled-jobs *pool*))))
    (is (false? @(:scheduled? job)))
    (is (false? (at/stop job)) "stopping a finished job reports that nothing was stopped")))

(deftest recurring-jobs-test
  (doseq [[label schedule] {"every" at/every "interspaced" at/interspaced}]
    (testing label
      (let [latch (CountDownLatch. 3)
            job   (schedule 5 #(.countDown latch) *pool*)]
        (is (.await latch 2 TimeUnit/SECONDS))
        (is (true? @(:scheduled? job)))
        (is (true? (at/stop job)))
        (is (false? @(:scheduled? job)))
        (is (empty? (at/scheduled-jobs *pool*)))))))

(deftest stop-by-id-test
  (let [job (at/after 60000 (fn []) *pool*)]
    (is (true? (at/stop (:id job) *pool*)))
    (is (false? (at/stop (:id job) *pool*)))
    (is (false? (at/stop 12345 *pool*)))))

(deftest kill-interrupts-a-running-one-shot-job-test
  (let [started     (promise)
        interrupted (promise)
        job         (at/after 0
                              #(try
                                 (deliver started true)
                                 (Thread/sleep 5000)
                                 (catch InterruptedException _
                                   (deliver interrupted true)))
                              *pool*)]
    (is (deref started 2000 false))
    (at/kill job)
    (is (deref interrupted 2000 false))))

(deftest recurring-job-that-throws-is-no-longer-scheduled-test
  (with-redefs [at/uncaught-exception-handler (fn [t _] (throw t))]
    (let [runs (atom 0)
          job  (at/every 5 #(do (swap! runs inc) (throw (ex-info "boom" {}))) *pool*)]
      (is (eventually #(false? @(:scheduled? job))))
      (is (empty? (at/scheduled-jobs *pool*)))
      (Thread/sleep 50)
      (is (= 1 @runs)))))

(deftest recurring-job-continues-when-the-handler-does-not-rethrow-test
  (with-redefs [at/uncaught-exception-handler (fn [_ _])]
    (let [latch (CountDownLatch. 3)
          job   (at/every 5 #(do (.countDown latch) (throw (ex-info "boom" {}))) *pool*)]
      (is (.await latch 2 TimeUnit/SECONDS))
      (is (true? @(:scheduled? job)))
      (is (= [job] (at/scheduled-jobs *pool*)))
      (at/stop job))))

(deftest stopped-jobs-are-released-immediately-test
  (let [jobs (doall (repeatedly 10 #(at/after 60000 (fn []) *pool*)))]
    (is (= 10 (queue-size)))
    (run! at/stop jobs)
    (is (= 0 (queue-size)))))

(deftest stop-and-reset-pool-test
  (testing ":stop lets scheduled one-shot jobs finish"
    (let [ran (promise)]
      (at/after 50 #(deliver ran true) *pool*)
      (at/stop-and-reset-pool! *pool*)
      (is (empty? (at/scheduled-jobs *pool*)))
      (is (deref ran 2000 false))))
  (testing ":kill drops them"
    (let [ran (promise)
          job (at/after 200 #(deliver ran true) *pool*)]
      (at/stop-and-reset-pool! *pool* :strategy :kill)
      (is (eventually #(false? @(:scheduled? job))))
      (is (= :dropped (deref ran 400 :dropped)))))
  (testing "the pool is usable afterwards"
    (let [ran (promise)]
      (at/after 0 #(deliver ran true) *pool*)
      (is (deref ran 2000 false))))
  (is (thrown? Exception (at/stop-and-reset-pool! *pool* :strategy :nope))))

(deftest show-schedule-test
  (is (str/includes? (with-out-str (at/show-schedule *pool*)) "No jobs"))
  (at/every 60000 (fn []) *pool* :initial-delay 60000 :desc "tick")
  (is (str/includes? (with-out-str (at/show-schedule *pool*)) "desc: \"tick\"")))

(deftest dates-use-the-24-hour-clock-test
  (let [afternoon (.getTime (.parse (java.text.SimpleDateFormat. "yyyy-MM-dd HH:mm:ss")
                                    "2024-01-01 15:23:35"))]
    (is (str/ends-with? (#'at/format-date afternoon) "15:23:35s"))))
