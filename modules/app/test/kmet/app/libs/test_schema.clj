(ns kmet.app.libs.test-schema
  "Local JSON Schema reference resolution, search text, declaration expansion,
   and parameter line rendering."
  (:require [clojure.test :as t]
            [kmet.app.libs.schema :as schema]))

(t/deftest test-resolve-ref-reads-only-local-references
  (let [root {:type "object"
              :properties {:options {:$ref "#/$defs/options"}}
              :$defs {:options {:type "object"
                                :properties {:mode {:type "string"}}
                                :description "options"}}}]
    (t/is (= root (schema/resolve-ref "#" root)) "# is the root")
    (t/is (= "options"
             (:description (schema/resolve-ref "#/$defs/options" root)))
          "a keyword-keyed document resolves")
    (t/is (= "options"
             (:description (schema/resolve-ref "#/$defs/options"
                                               {:$defs {"options" {:description "options"}}})))
          "a string-keyed document resolves")
    (t/is (= ["a" "b"]
             (schema/resolve-ref "#/$defs/a%2Fb"
                                 {:$defs {"a/b" ["a" "b"]}}))
          "pointer segments are URI-decoded")
    (t/is (= {:type "string"}
             (schema/resolve-ref "#/$defs/a~1b" {:$defs {:a/b {:type "string"}}}))
          "~1 is /")
    (t/is (= {:type "string"}
             (schema/resolve-ref "#/$defs/a~0b" {:$defs {"a~b" {:type "string"}}}))
          "~0 is ~")
    (t/is (= {:type "string"}
             (schema/resolve-ref "#/$defs/a%20b" {:$defs {"a b" {:type "string"}}}))
          "%20 decodes to a space")
    (t/is (nil? (schema/resolve-ref "#/$defs/%E0" {:$defs {"x" {}}}))
          "a malformed percent escape names nothing")
    (t/is (nil? (schema/resolve-ref "#/$defs/%ZZ" {:$defs {"x" {}}})))
    (t/is (nil? (schema/resolve-ref "#/$defs/missing" {:$defs {}})))
    (t/is (nil? (schema/resolve-ref "https://example.com/schema.json" root))
          "a remote reference is not local")))

(t/deftest test-schema-text-follows-references
  (let [schema {:type "object"
                :properties {:options {:$ref "#/$defs/options"}}
                :$defs {:options {:type "object"
                                  :properties {:mode {:type "string"
                                                      :description "reconciliation"}}}
                        :unused {:description "forecast"}}}]
    (t/is (some #{"reconciliation"} (schema/schema-text schema))
          "a description behind the reference is searchable")
    (t/is (not (some #{"forecast"} (schema/schema-text schema)))
          "an unreferenced definition is not searchable")))

(t/deftest test-schema-text-does-not-re-read-the-root
  (t/is (= ["root" ":child"]
           (vec (schema/schema-text {:description "root"
                                     :properties {:child {:$ref "#"}}})))
        "a reference back to the root adds no words"))

(t/deftest test-schema-text-reads-a-definition-once
  (let [schema {:type "object"
                :properties {:tree {:$ref "#/$defs/Node"}}
                :$defs {:Node {:type "object"
                               :properties {:value {:description "node value"}
                                            :next {:$ref "#/$defs/Node"}}}}}]
    (t/is (= [":tree" ":value" "node value" ":next"]
             (vec (schema/schema-text schema)))
          "the recursive definition is walked once, without looping")))

(t/deftest test-expand-local-refs-for-a-declaration
  (let [schema {:type "object"
                :properties {:options {:$ref "#/$defs/options"
                                       :description "override"}}
                :$defs {:options {:type "object"
                                  :properties {:mode {:type "string"}}}}}]
    (t/is (= {:type "object"
              :properties {:options {:type "object"
                                     :description "override"
                                     :properties {:mode {:type "string"}}}}}
             (schema/expand-local-refs schema))
          "the reference is replaced, its siblings win, and $defs is gone")
    (t/is (= {:type "object"}
             (schema/expand-local-refs {:type "object"}))
          "a schema without references passes through")
    (t/is (= {:$ref 42} (schema/expand-local-refs {:$ref 42}))
          "a non-string $ref is malformed data, not a pointer")))

(t/deftest test-expand-local-refs-keeps-recursive-references
  (let [schema {:type "object"
                :properties {:tree {:$ref "#/$defs/Node"}}
                :$defs {:Node {:type "object"
                               :properties {:next {:$ref "#/$defs/Node"}}}}}
        expanded (schema/expand-local-refs schema)]
    (t/is (= "#/$defs/Node"
             (get-in expanded [:properties :tree :properties :next :$ref]))
          "the cyclic reference stays a reference")
    (t/is (map? (:$defs expanded))
          "the definitions stay when a reference still points into them")))

(t/deftest test-expand-local-refs-leaves-a-remote-reference
  (let [schema {:properties {:remote {:$ref "https://example.com/schema.json"}}}]
    (t/is (= schema (schema/expand-local-refs schema)))))

(t/deftest test-param-lines-renders-properties
  (let [schema {:type "object"
                :properties {"query" {:type "string" :description "Search text"}
                             "limit" {:type "integer" :default 10}
                             "mode" {:enum ["fast" "slow"]}}
                :required ["query"]}]
    (t/is (= ["limit (integer, optional, default: 10)"
              "mode (any, optional, enum: [\"fast\" \"slow\"])"
              "query (string, required) — Search text"]
             (schema/param-lines schema)))
    (t/is (= ["limit (integer, optional, default: 10)"
              "mode (any, optional)"
              "query (string, required) — Search text"]
             (schema/param-lines schema {:enum? false})))
    (t/is (= [] (schema/param-lines {})))))

(t/deftest test-param-lines-mixed-key-ref-override
  (let [schema {"type" "object"
                "properties" {"options" {"$ref" "#/$defs/options"
                                         "description" "override"}}
                "$defs" {"options" {:type "object"
                                    :description "target"}}}]
    (t/is (= ["options (object, optional) — override"]
             (schema/param-lines schema)))))

(t/deftest test-param-lines-reads-string-keyed-schemas
  (let [schema {"type" "object"
                "properties" {"query" {"type" "string"
                                       "description" "Search text"}
                              "limit" {"type" "integer" "default" 10}
                              "flag" {"default" false}
                              "empty" {"default" nil}
                              "mode" {"enum" ["fast" "slow"]}}
                "required" ["query"]}]
    (t/is (= ["empty (any, optional, default: nil)"
              "flag (any, optional, default: false)"
              "limit (integer, optional, default: 10)"
              "mode (any, optional, enum: [\"fast\" \"slow\"])"
              "query (string, required) — Search text"]
             (schema/param-lines schema)))))