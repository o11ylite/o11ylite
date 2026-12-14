;; ---------------------------------------------------------
;; o11ylite.notebook.store
;;
;; SQLite CRUD operations for notebooks and notebook_cells.
;; Query payloads are stored as nippy-frozen BLOBs, thawed on read.
;; ---------------------------------------------------------

(ns o11ylite.notebook.store
  (:require
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as rs]
    [taoensso.nippy :as nippy]))

;; ---------------------------------------------------------
;; Private Helpers

(defn- -now-ms
  []
  (System/currentTimeMillis))

(defn- -parse-query
  "Thaw a nippy-frozen query BLOB back into Clojure data."
  [^bytes query-bytes]
  (nippy/thaw query-bytes))

(defn- -serialize-query
  "Freeze a query map into a nippy byte array for BLOB storage."
  [query-map]
  (nippy/freeze query-map))

(defn- -parse-cell-row
  "Parse a raw cell DB row, thawing the query BLOB."
  [row]
  (when row
    (update row :query -parse-query)))

;; ---------------------------------------------------------
;; Notebook CRUD

(defn create-notebook!
  "Insert a new notebook. Returns the id."
  [sqlite id {:keys [name description]}]
  (let [now (-now-ms)]
    (jdbc/execute!
      sqlite
      ["INSERT INTO notebooks (id, name, description, created_at, updated_at)
        VALUES (?, ?, ?, ?, ?)"
       id name description now now])
    id))

(defn update-notebook!
  "Update a notebook's metadata by ID."
  [sqlite id {:keys [name description]}]
  (let [now (-now-ms)]
    (jdbc/execute!
      sqlite
      ["UPDATE notebooks
        SET name = ?, description = ?, updated_at = ?
        WHERE id = ?"
       name description now id])))

(defn delete-notebook!
  "Delete a notebook by ID. Cells cascade-delete."
  [sqlite id]
  (jdbc/execute!
    sqlite
    ["DELETE FROM notebooks WHERE id = ?" id]))

(defn notebook-exists?
  "True when a notebook with this ID exists."
  [sqlite id]
  (boolean (jdbc/execute-one! sqlite ["SELECT 1 AS one FROM notebooks WHERE id = ?" id])))

(defn get-notebook-by-id
  "Fetch a notebook by ID with its cells. Returns nil if not found."
  [sqlite id]
  (when-let [notebook (jdbc/execute-one!
                        sqlite
                        ["SELECT * FROM notebooks WHERE id = ?" id]
                        {:builder-fn rs/as-unqualified-lower-maps})]
    (let [cells (->> (jdbc/execute!
                       sqlite
                       ["SELECT * FROM notebook_cells WHERE notebook_id = ? ORDER BY position ASC" id]
                       {:builder-fn rs/as-unqualified-lower-maps})
                     (mapv -parse-cell-row))]
      (assoc notebook :cells cells))))

(defn list-notebooks
  "Fetch all notebooks with cell counts, ordered by updated_at desc."
  [sqlite]
  (jdbc/execute!
    sqlite
    ["SELECT n.*, COUNT(c.id) AS cell_count
      FROM notebooks n
      LEFT JOIN notebook_cells c ON c.notebook_id = n.id
      GROUP BY n.id
      ORDER BY n.updated_at DESC"]
    {:builder-fn rs/as-unqualified-lower-maps}))

;; ---------------------------------------------------------
;; Cell CRUD

(defn create-cell!
  "Insert a new cell at the end of a notebook. Returns the cell id."
  [sqlite id {:keys [notebook_id title description query_mode query pinned_from pinned_to]}]
  (let [now (-now-ms)
        max-pos (or (:max_pos (jdbc/execute-one!
                                sqlite
                                ["SELECT MAX(position) AS max_pos FROM notebook_cells WHERE notebook_id = ?" notebook_id]
                                {:builder-fn rs/as-unqualified-lower-maps}))
                    -1)
        position (inc max-pos)]
    (jdbc/execute!
      sqlite
      ["INSERT INTO notebook_cells (id, notebook_id, position, title, description, query_mode, query, pinned_from, pinned_to, created_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
       id notebook_id position title description query_mode (-serialize-query query)
       pinned_from pinned_to now now])
    id))

(defn update-cell!
  "Update a cell's content by ID within a notebook.
   Returns true when the cell belonged to the notebook and was updated."
  [sqlite notebook-id id {:keys [title description query_mode query pinned_from pinned_to]}]
  (let [now (-now-ms)
        result (jdbc/execute!
                 sqlite
                 ["UPDATE notebook_cells
                   SET title = ?, description = ?, query_mode = ?, query = ?, pinned_from = ?, pinned_to = ?, updated_at = ?
                   WHERE id = ? AND notebook_id = ?"
                  title description query_mode (-serialize-query query) pinned_from pinned_to now id notebook-id])]
    (pos? (or (::jdbc/update-count (first result)) 0))))

(defn update-notebook-with-cells!
  "Update a notebook's metadata and replace every cell in one transaction.
   `cells` is ordered; each cell must carry its own :id plus the fields
   accepted by create-cell!. Returns nil."
  [sqlite id {:keys [name description]} cells]
  (jdbc/with-transaction [tx sqlite]
    (update-notebook! tx id {:name name :description description})
    (jdbc/execute! tx ["DELETE FROM notebook_cells WHERE notebook_id = ?" id])
    (doseq [cell cells]
      (create-cell! tx (:id cell) (assoc cell :notebook_id id)))))

(defn delete-cell!
  "Delete a cell by ID within a notebook and renumber remaining cells so
   positions stay contiguous. Returns true when the cell was deleted."
  [sqlite notebook-id id]
  (jdbc/with-transaction [tx sqlite]
    (if-let [cell (jdbc/execute-one!
                    tx
                    ["SELECT notebook_id, position FROM notebook_cells WHERE id = ? AND notebook_id = ?"
                     id notebook-id]
                    {:builder-fn rs/as-unqualified-lower-maps})]
      (do
        (jdbc/execute!
          tx
          ["DELETE FROM notebook_cells WHERE id = ? AND notebook_id = ?" id notebook-id])
        (jdbc/execute!
          tx
          ["UPDATE notebook_cells SET position = position - 1, updated_at = ? WHERE notebook_id = ? AND position > ?"
           (-now-ms) (:notebook_id cell) (:position cell)])
        true)
      false)))

(defn move-cell!
  "Move a cell up or down within its notebook.
   Direction is :up or :down. Swaps positions with the adjacent cell.
   Returns true when the cell belongs to the notebook."
  [sqlite notebook-id cell-id direction]
  (jdbc/with-transaction [tx sqlite]
    (if-let [cell (jdbc/execute-one!
                    tx
                    ["SELECT id, notebook_id, position FROM notebook_cells WHERE id = ? AND notebook_id = ?"
                     cell-id notebook-id]
                    {:builder-fn rs/as-unqualified-lower-maps})]
      (do
        (let [current-pos (:position cell)
              neighbor-sql (case direction
                             :up ["SELECT id, position FROM notebook_cells WHERE notebook_id = ? AND position < ? ORDER BY position DESC LIMIT 1" notebook-id current-pos]
                             :down ["SELECT id, position FROM notebook_cells WHERE notebook_id = ? AND position > ? ORDER BY position ASC LIMIT 1" notebook-id current-pos])
              neighbor (jdbc/execute-one!
                         tx
                         neighbor-sql
                         {:builder-fn rs/as-unqualified-lower-maps})]
          (when neighbor
            (let [now (-now-ms)
                  neighbor-pos (:position neighbor)]
              (jdbc/execute!
                tx
                ["UPDATE notebook_cells SET position = ?, updated_at = ? WHERE id = ? AND notebook_id = ?"
                 neighbor-pos now cell-id notebook-id])
              (jdbc/execute!
                tx
                ["UPDATE notebook_cells SET position = ?, updated_at = ? WHERE id = ? AND notebook_id = ?"
                 current-pos now (:id neighbor) notebook-id]))))
        true)
      false)))

(defn touch-notebook!
  "Update a notebook's updated_at timestamp."
  [sqlite id]
  (let [now (-now-ms)]
    (jdbc/execute!
      sqlite
      ["UPDATE notebooks SET updated_at = ? WHERE id = ?" now id])))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[integrant.repl.state :refer [system]])
  (def sqlite (:db/sqlite system))

  ;; Create a notebook
  (create-notebook! sqlite "nb-1"
                    {:name "Debug session"
                     :description "Investigating latency spike"})

  ;; List all
  (list-notebooks sqlite)

  ;; Get with cells
  (get-notebook-by-id sqlite "nb-1")

  ;; Add a cell
  (create-cell! sqlite "cell-1"
                {:notebook_id "nb-1"
                 :title "Error count"
                 :query_mode "events"
                 :query {:filter {:field "service" :op "=" :value "frontend"}
                         :aggregations [{:id "A" :field "*" :function "count"}]
                         :visualization {:type "table"}}})

  ;; Delete notebook (cascades)
  (delete-notebook! sqlite "nb-1")

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
