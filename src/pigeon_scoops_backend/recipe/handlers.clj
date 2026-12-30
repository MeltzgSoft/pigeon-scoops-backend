(ns pigeon-scoops-backend.recipe.handlers
  (:require [pigeon-scoops-backend.crud :as crud]
            [pigeon-scoops-backend.db.datomic :as d]
            [pigeon-scoops-backend.middleware :as mw]
            [pigeon-scoops-backend.recipe.db :as recipe-db]
            [pigeon-scoops-backend.recipe.transforms :as transforms]
            [pigeon-scoops-backend.utils :refer [recipe-editor?]]
            [ring.util.response :as rr]))

(defn- visible-recipe
  "Mystery recipes are only shown in full to users that can edit them, who need
  the details to be able to write the recipe back"
  [request recipe]
  (cond-> recipe
    (not (recipe-editor? request)) (transforms/anonymize-mystery-recipe)))

(defn list-all-recipes! [{::mw/keys [datomic] :as request}]
  (rr/response (mapv (comp #(dissoc % :recipe/ingredients)
                           transforms/sort-instructions
                           (partial visible-recipe request))
                     (d/list-entities! datomic :recipe))))

(defn create-recipe! [{::mw/keys [datomic] {:keys [body]} :parameters}]
  (crud/create! datomic "/recipes" body))

(defn retrieve-recipe! [{::mw/keys                                                       [datomic]
                         {{:keys [recipe-id]} :path {:keys [amount amount-unit]} :query} :parameters
                         :as                                                             request}]
  (let [recipe        (->> (crud/find-entity! datomic :recipe recipe-id)
                           (visible-recipe request)
                           (transforms/sort-instructions)
                           (recipe-db/assoc-ingredient-names! datomic))
        scaled-recipe (when (and recipe amount amount-unit)
                        (transforms/scale-recipe recipe [amount amount-unit]))]
    (cond (not= (nil? amount) (nil? amount-unit))
          (rr/bad-request {:type    "invalid-amount"
                           :message "Both amount and amount-unit must be specified or nil"
                           :data    {:amount amount :amount-unit amount-unit}})
          (not recipe)
          (crud/not-found :recipe recipe-id)
          (and amount (nil? scaled-recipe))
          (rr/bad-request {:type    "invalid-amount"
                           :message "Recipe cannot be converted to requested amount unit"
                           :data    (merge (select-keys recipe [:recipe/amount]) {:amount-unit amount-unit})})
          :else
          (rr/response (update (or scaled-recipe recipe) :recipe/ingredients vec)))))

(defn update-recipe! [{::mw/keys [datomic] {{:keys [recipe-id]} :path :keys [body]} :parameters}]
  (crud/update! datomic :recipe recipe-id (constantly body)))

(defn delete-recipe! [{::mw/keys [datomic] {{:keys [recipe-id]} :path} :parameters}]
  (crud/delete! datomic :recipe recipe-id))

(defn retrieve-recipe-bom! [{::mw/keys                                                       [datomic]
                             {{:keys [recipe-id]} :path {:keys [amount amount-unit]} :query} :parameters
                             :as                                                             request}]
  ;; the bom can be read for deleted recipes, so their mysteries are kept too
  (let [recipe (d/retrieve-entity! datomic {:recipe/id recipe-id} :include-deleted? true)]
    (if (and (:recipe/mystery? recipe) (not (recipe-editor? request)))
      (-> (rr/response {:type    :authorization-required
                        :message "Only recipe editors can see the bom of a mystery recipe"
                        :data    (str "recipe-id " recipe-id)})
          (rr/status 401))
      (rr/response (recipe-db/grocery-bom! datomic [{:recipe/id     recipe-id
                                                     :recipe/amount [amount amount-unit]}])))))
