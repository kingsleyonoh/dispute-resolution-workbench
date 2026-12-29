(ns drw.ecosystem.nats-connection-test
  (:require [clojure.test :refer [deftest is testing]]
            [drw.ecosystem.nats-connection :as nats]))

(deftest disabled-nats-connection-does-not-call-client-factory
  (let [calls (atom 0)
        conn (nats/connect! {:nats-enabled false
                             :nats-url "nats://localhost:4222"
                             :nats-connect-fn #(swap! calls inc)})]
    (is (= 0 @calls))
    (is (= :disabled (:status conn)))
    (is (= false (:enabled? conn)))
    (is (nil? (:connection conn)))))

(deftest enabled-nats-connection-publishes-subscribes-and-closes
  (let [calls (atom [])
        handled (atom [])
        client {:publish-fn (fn [subject payload opts]
                              (swap! calls conj [:publish subject payload opts])
                              {:status :published :sequence 42})
                :subscribe-fn (fn [subject handler opts]
                                (swap! calls conj [:subscribe subject opts])
                                (handler {:subject subject :payload {:id "evt-1"}})
                                {:status :subscribed :subject subject})
                :close-fn (fn []
                            (swap! calls conj [:close])
                            {:status :closed})}
        conn (nats/connect! {:nats-enabled true
                             :nats-url "nats://localhost:4222"
                             :nats-creds-path "config/nats.creds"
                             :nats-stream-name "ECOSYSTEM_EVENTS"
                             :nats-connect-fn
                             (fn [opts]
                               (swap! calls conj [:connect opts])
                               client)})]
    (is (= :connected (:status conn)))
    (is (= {:status :published :sequence 42}
           (nats/publish! conn
                          "contract.obligation.breached"
                          {:obligation-id "OBL-1"}
                          {:message-id "msg-1"})))
    (is (= {:status :subscribed
            :subject "contract.obligation.breached"}
           (nats/subscribe! conn
                            "contract.obligation.breached"
                            #(swap! handled conj %)
                            {:durable-name "drw-contracts"})))
    (is (= {:status :closed} (nats/close! conn)))
    (is (= [{:subject "contract.obligation.breached"
             :payload {:id "evt-1"}}]
           @handled))
    (is (= :connect (ffirst @calls)))
    (is (= "nats://localhost:4222"
           (get-in (first @calls) [1 :url])))))

(deftest enabled-nats-connection-rejects-incomplete-config
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"NATS configuration is incomplete"
       (nats/connect! {:nats-enabled true
                       :nats-url ""
                       :nats-connect-fn (fn [_] {})}))))

(deftest real-jnats-publish-and-subscribe-when-nats-url-configured
  (if-let [nats-url (not-empty (System/getenv "NATS_URL"))]
    (testing "real jnats transport connects, subscribes, publishes, and closes cleanly"
      (let [received (promise)
            conn (nats/connect! {:nats-enabled true
                                 :nats-url nats-url
                                 :nats-stream-name "ECOSYSTEM_EVENTS"})]
        (try
          (is (= :connected (:status conn)))
          (is (= {:status :subscribed :subject "drw.test.obligation.breached"}
                 (nats/subscribe! conn
                                  "drw.test.obligation.breached"
                                  #(deliver received %))))
          (is (= {:status :published :subject "drw.test.obligation.breached"}
                 (nats/publish! conn
                                "drw.test.obligation.breached"
                                {:obligation_id "OBL-LIVE-1" :currency "EUR"})))
          (let [msg (deref received 5000 :timeout)]
            (is (not= :timeout msg))
            (is (= "drw.test.obligation.breached" (:subject msg)))
            (is (= "OBL-LIVE-1" (get-in msg [:payload :obligation_id]))))
          (testing "throwing message handler does not crash NATS dispatcher thread"
            (let [second-msg (promise)
                  errors (atom [])
                  count* (atom 0)]
              (nats/subscribe! conn
                               "drw.test.resilient.handler"
                               (fn [msg]
                                 (if (= 1 (swap! count* inc))
                                   (throw (RuntimeException. "simulated handler failure"))
                                   (deliver second-msg msg)))
                               {:on-error (fn [ex _msg] (swap! errors conj (.getMessage ex)))})
              (nats/publish! conn "drw.test.resilient.handler" {:seq 1})
              (nats/publish! conn "drw.test.resilient.handler" {:seq 2})
              (let [delivered (deref second-msg 5000 :timeout)]
                (is (not= :timeout delivered))
                (is (= 2 (get-in delivered [:payload :seq])))
                (is (= ["simulated handler failure"] @errors)))))
          (finally
            (is (= {:status :closed} (nats/close! conn)))))))
    (testing "without NATS_URL configured, disabled connection remains a clean no-op"
      (is (= :disabled (:status (nats/connect! {:nats-enabled false})))))))
