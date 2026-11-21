(ns zent.naming-test
  (:require [clojure.test :refer [deftest is testing]]
            [zent.naming :as naming]))

(deftest naming-test
  (testing "a preset-local one-shot is <preset>.<short> inside, <preset>/<short> shown, <short> under its preset"
    (is (= :p.seed (naming/local-key :p :seed)))
    (is (= "p/seed" (naming/display-name :p.seed)))
    (is (= "seed" (naming/label :p.seed))))
  (testing "a catalog component keeps its name"
    (is (= "db" (naming/display-name :db) (naming/label :db))))
  (testing "what a person types: either form, a leading colon tolerated"
    (is (= :p.seed (naming/parse-name "p/seed") (naming/parse-name "p.seed") (naming/parse-name ":p/seed")))
    (is (= :db (naming/parse-name "db")))))
