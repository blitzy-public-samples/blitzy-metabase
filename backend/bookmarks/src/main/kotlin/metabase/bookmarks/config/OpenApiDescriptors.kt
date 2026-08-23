/*
 * ============================================================================
 *  OpenApiDescriptors — the bookmarks module's OpenAPI contribution
 * ============================================================================
 *
 *  The retained Clojure application does not merely *offer* an OpenAPI
 *  description of each route: it demands one. The `OpenAPISpec` protocol is
 *  extended to `Object` with a throw — "Handler does not implement OpenAPISpec:
 *  did you forget to wrap it in handler-with-open-api-spec?"
 *  (`src/metabase/api/open_api.clj:27-31`) — and `root-open-api-object` walks
 *  EVERY handler in the route map (`src/metabase/api/open_api.clj:326-345`). A
 *  wrong or missing contribution therefore makes `GET /api/docs/openapi.json`
 *  and the blocking `bun run generate-openapi` / `bun run lint-openapi` scripts
 *  (`package.json:531-532`) THROW, rather than quietly omitting three paths.
 *
 *  This file is the content of that contribution. It reproduces, in Kotlin,
 *  what `metabase.api.macros.defendpoint.open-api` derives from the four
 *  `defendpoint` forms in `src/metabase/bookmarks/api.clj`, so that the
 *  regenerated `resources/openapi/openapi.json` keeps exactly three paths, four
 *  operations and four operationIds.
 *
 *  Deliberately NOT a Spring bean. There is no `@Configuration`, no
 *  `@Component` and no injected collaborator, because the module's
 *  `ModuleHandler.openApiSpec(prefix)` must answer before `init` has run, with
 *  no application context, no `DataSource` and no database — which is exactly
 *  the situation `generate-openapi` runs in. Everything here is a pure function
 *  of its `prefix` argument over immutable constants: no I/O, no clock, no
 *  randomness, no system properties, no mutable state and no lazy initializer
 *  that could fail. Calling any member twice returns deeply equal values.
 *
 *  The seam (AAP §0.2.4): this file references none of the eight SPI types and
 *  no retained-runtime type of any kind. It declares no imports at all, which
 *  is the strongest form the rule can take here — the bytecode constant-pool
 *  check and the source string-literal scan both have nothing to find.
 */

package metabase.bookmarks.config

/**
 * The OpenAPI path items for the four `/api/bookmark` operations.
 *
 * ## What is frozen, and why it may not be "improved"
 *
 * The wire format is frozen (AAP §0.2.4). Paths, methods, operationIds,
 * summaries, descriptions, parameter names, status-code keys and JSON key names
 * all reproduce what the retained generator emits today; the only intentional
 * difference anywhere in this file is the fifth enum member described under
 * [MODEL_ENUM]. Every literal below is therefore a contract term, not a
 * stylistic choice, and each is attributed to the line of retained source it
 * comes from.
 *
 * ## The algorithm, not its results
 *
 * `operationId`, `summary` and the full path are *derived* here exactly as the
 * retained generator derives them, rather than pasted in as finished strings:
 *
 *  - full path — `stripTrailingSlash(prefix + localPath)`, from
 *    `src/metabase/api/macros/defendpoint/open_api.clj:263-266`, where
 *    `strip-trailing-slash` is `(str/replace s #"/$" "")` (`:250-253`) and
 *    removes ONE trailing slash. See [stripTrailingSlash].
 *  - `operationId` — `src/metabase/api/macros/defendpoint/open_api.clj:45-51`.
 *    See [operationId].
 *  - `summary` — `src/metabase/api/macros/defendpoint/open_api.clj:226`. See
 *    [summary].
 *  - `tags` — `[prefix]`, added around the path item at
 *    `src/metabase/api/macros/defendpoint/open_api.clj:269`. Note that this is
 *    the PREFIX, while `summary` and `operationId` use the FULL PATH; conflating
 *    the two is the classic failure mode here.
 *
 * ## The value-type contract
 *
 * The returned tree is plain data: `String` keys throughout, and `String`,
 * `Int`, `Boolean`, `List` and `Map` values — nothing else, and in particular no
 * attempt at keywordization. The compat module's Ring conversion owns that step
 * and does it position-aware, lifting the method keys and the structural keys
 * while leaving path names, status codes, media types and schema names as
 * strings, and additionally lifting the `in` and `type` VALUES because the
 * retained schemas declare them as keyword enums
 * (`src/metabase/api/open_api.clj:80-84`).
 *
 * Three type distinctions are load-bearing, because
 * `metabase.api.open-api/root-open-api-object` validates its result against a
 * CLOSED schema (`src/metabase/api/open_api.clj:326-331`) and a wrong type or a
 * stray key fails OpenAPI generation outright:
 *
 *  - a parameter's `required` is a `Boolean` (`::parameter`, `:260`), whereas an
 *    object schema's `required` is a `List<String>`
 *    (`::parameter.schema.object`, `:148`);
 *  - `minimum` is an `Int` (`::parameter.schema.integer`, `:123`);
 *  - `enum` members stay `String`s.
 *
 * Being closed also means no key may appear beyond those the retained generator
 * emits. `deprecated` is absent because no bookmarks endpoint is deprecated, and
 * `components` is absent because bookmarks uses only inline schemas: the
 * retained generator's contribution there is the empty `{"schemas": {}}`
 * (verified by running it), which deep-merges to nothing, and the root object
 * always creates a `components` of its own for its security schemes
 * (`src/metabase/api/open_api.clj:341-345`).
 *
 * Insertion order is free — the generated artifact is key-sorted at every level
 * — but it follows the retained generator's order anyway so a reviewer can read
 * the two side by side. ARRAY order, by contrast, is part of the contract:
 * `model` precedes `id` in `parameters`, and `type` precedes `item_id` in the
 * ordering element's `required` list.
 */
object OpenApiDescriptors {

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    /**
     * The bookmarkable model names, in source order.
     *
     * Ported from `Models` at `src/metabase/bookmarks/api.clj:14-17`, which is
     * `(into [:enum] ["card" "dashboard" "collection" "document"
     * "exploration"])`. One declaration serves both places the enum appears —
     * the `model` path parameter and the `orderings[].type` property — so the
     * two cannot drift apart.
     *
     * ### Five members, and the contract correction that entails
     *
     * The committed `resources/openapi/openapi.json` lists FOUR members in both
     * places, having been generated before `exploration` was added to the
     * runtime enum. AAP §0.9.3 conflict **C-10** settles the disagreement in
     * favour of the Clojure source as the behavioural authority: the runtime
     * accepts five values, so the description must advertise five. Regenerating
     * the artifact therefore adds `"exploration"` in three places (the `model`
     * parameter of both `post` and `delete`, and `orderings[].type`), and that
     * diff ships as a deliberate contract correction called out in the pull
     * request rather than as a parity failure.
     *
     * Emitting four to make the diff empty would describe an endpoint that does
     * not exist, and hand-editing the generated artifact would make it disagree
     * with the code it describes. Neither is done.
     */
    val MODEL_ENUM: List<String> = listOf(
        "card",
        "dashboard",
        "collection",
        "document",
        "exploration",
    )

    /**
     * The OpenAPI Paths Object fragment for this module: full path -> method ->
     * path item.
     *
     * Three keys, four operations. `POST` and `DELETE` share the single
     * `{model}/{id}` key — they are two methods of one path item, exactly as
     * `deep-merge` produces in
     * `src/metabase/api/macros/defendpoint/open_api.clj:268-270` — so this
     * never emits two separate path entries for them.
     *
     * @param prefix the mount point the retained router passes in, which in
     *   production is `"/api" + "/bookmark"`: `route-map->open-api-spec`
     *   composes `(str prefix next-prefix)`
     *   (`src/metabase/api/util/handlers.clj:31`) over the `"/api"` that
     *   `root-open-api-object` supplies (`src/metabase/api/open_api.clj:332`).
     *   It is a parameter rather than a constant precisely so the mount point
     *   is not hard-coded, and the function is correct for any value: no
     *   normalization, lower-casing or validation is applied beyond the single
     *   trailing-slash removal the retained generator performs, so behaviour
     *   matches it even for inputs production never produces (see
     *   [stripTrailingSlash]).
     * @return an immutable, deeply-equal-on-every-call tree of plain data.
     */
    fun paths(prefix: String): Map<String, Any?> {
        // The three keys are distinct for every possible prefix, because they
        // differ in the non-slash text that follows it. The create and delete
        // endpoints derive their key from one shared local-path constant, so
        // they cannot drift onto two path items.
        val listPath = fullPath(prefix, LIST_ENDPOINT.localPath)
        val orderingPath = fullPath(prefix, REORDER_ENDPOINT.localPath)
        val itemPath = fullPath(prefix, CREATE_ENDPOINT.localPath)
        return mapOf(
            listPath to mapOf(
                LIST_ENDPOINT.method to operation(prefix, listPath, LIST_ENDPOINT),
            ),
            orderingPath to mapOf(
                REORDER_ENDPOINT.method to operation(prefix, orderingPath, REORDER_ENDPOINT),
            ),
            itemPath to mapOf(
                CREATE_ENDPOINT.method to operation(prefix, itemPath, CREATE_ENDPOINT),
                DELETE_ENDPOINT.method to operation(prefix, itemPath, DELETE_ENDPOINT),
            ),
        )
    }

    /**
     * The whole OpenAPI object this module contributes: `{"paths": ...}`, and
     * nothing else.
     *
     * This is the ready-to-return form, equivalent to what the retained
     * `open-api-spec` produces for a namespace minus its empty `components`
     * branch (`src/metabase/api/macros/defendpoint/open_api.clj:261-273`).
     *
     * Use exactly one of the two entry points, never both: a module handler that
     * returns `contribution(prefix)` must not wrap it again, and one that builds
     * its own top-level map must call [paths] instead. Either way `paths` ends
     * up as the only top-level key.
     *
     * @param prefix as documented on [paths].
     */
    fun contribution(prefix: String): Map<String, Any?> = mapOf(KEY_PATHS to paths(prefix))

    // -----------------------------------------------------------------------
    // Frozen literals — structural JSON keys
    //
    // Named rather than inlined so that the wire format is stated once, and so
    // that a key which doubles as a property NAME (`type`, `id`) cannot be
    // confused with its structural use.
    // -----------------------------------------------------------------------

    private const val KEY_PATHS = "paths"
    private const val KEY_OPERATION_ID = "operationId"
    private const val KEY_SUMMARY = "summary"
    private const val KEY_DESCRIPTION = "description"
    private const val KEY_PARAMETERS = "parameters"
    private const val KEY_RESPONSES = "responses"
    private const val KEY_REQUEST_BODY = "requestBody"
    private const val KEY_TAGS = "tags"
    private const val KEY_CONTENT = "content"
    private const val KEY_SCHEMA = "schema"
    private const val KEY_TYPE = "type"
    private const val KEY_ENUM = "enum"
    private const val KEY_REQUIRED = "required"
    private const val KEY_PROPERTIES = "properties"
    private const val KEY_ITEMS = "items"
    private const val KEY_MINIMUM = "minimum"
    private const val KEY_IN = "in"
    private const val KEY_NAME = "name"

    // -----------------------------------------------------------------------
    // Frozen literals — schema vocabulary
    //
    // Emitted as lower-case strings; the compat module's Ring conversion lifts
    // the `in` and `type` values to keywords for the retained schemas.
    // -----------------------------------------------------------------------

    private const val TYPE_STRING = "string"
    private const val TYPE_INTEGER = "integer"
    private const val TYPE_OBJECT = "object"
    private const val TYPE_ARRAY = "array"
    private const val IN_PATH = "path"
    private const val MEDIA_TYPE_JSON = "application/json"

    // -----------------------------------------------------------------------
    // Frozen literals — path punctuation
    //
    // Used by the derivations at the foot of this object: the separator both
    // terminates a strippable path and becomes `-` in an operationId, and the
    // braces of a template segment are removed from an operationId.
    // -----------------------------------------------------------------------

    private const val PATH_SEPARATOR = '/'
    private const val OPERATION_ID_SEPARATOR = '-'
    private const val OPENING_BRACE = '{'
    private const val CLOSING_BRACE = '}'

    // -----------------------------------------------------------------------
    // Frozen literals — methods and local paths
    // -----------------------------------------------------------------------

    /**
     * Method tokens, lower-case because that is what `(name method)` yields for
     * the `:get` / `:post` / `:put` / `:delete` keywords the retained endpoints
     * declare (`src/metabase/bookmarks/api.clj:37,48,64,80`). [operationId]
     * consumes them as-is and [summary] upper-cases them.
     */
    private const val METHOD_GET = "get"
    private const val METHOD_POST = "post"
    private const val METHOD_PUT = "put"
    private const val METHOD_DELETE = "delete"

    /**
     * Route paths relative to the mount point, in OpenAPI brace form.
     *
     * The retained generator reads Compojure-style paths off the endpoint —
     * `"/"`, `"/:model/:id"`, `"/ordering"`
     * (`src/metabase/bookmarks/api.clj:37,48,64,80`) — and rewrites each colon
     * segment with `#"/:([^/]+)"` -> `"/{$1}"`
     * (`src/metabase/api/macros/defendpoint/open_api.clj:263-264`). Since this
     * module declares its routes rather than parsing them, the already-rewritten
     * brace form is declared directly; the derivation is recorded here so the
     * correspondence with the retained source stays checkable.
     */
    private const val LOCAL_PATH_LIST = "/"
    private const val LOCAL_PATH_ORDERING = "/ordering"
    private const val LOCAL_PATH_ITEM = "/{model}/{id}"

    // -----------------------------------------------------------------------
    // Frozen literals — descriptions
    //
    // Each is the endpoint's docstring, verbatim. `path-item` emits it as the
    // path item's `description`
    // (`src/metabase/api/macros/defendpoint/open_api.clj:227`), and the retained
    // schema requires the key to be present
    // (`src/metabase/api/open_api.clj:286`).
    // -----------------------------------------------------------------------

    /**
     * `src/metabase/bookmarks/api.clj:38`. The missing full stop is faithful:
     * this docstring genuinely has none, while the other three do.
     */
    private const val DESCRIPTION_LIST = "Fetch all bookmarks for the user"

    /** `src/metabase/bookmarks/api.clj:49`. */
    private const val DESCRIPTION_CREATE = "Create a new bookmark for user."

    /** `src/metabase/bookmarks/api.clj:65`. */
    private const val DESCRIPTION_DELETE =
        "Delete a bookmark. Will delete a bookmark assigned to the user making the request by model and id."

    /** `src/metabase/bookmarks/api.clj:81`. */
    private const val DESCRIPTION_REORDER = "Sets the order of bookmarks for user."

    // -----------------------------------------------------------------------
    // Frozen literals — parameter and property names
    // -----------------------------------------------------------------------

    /** Route parameters of the create and delete operations. */
    private const val PARAM_MODEL = "model"
    private const val PARAM_ID = "id"

    /** Request-body properties of the reorder operation. */
    private const val PROPERTY_ORDERINGS = "orderings"
    private const val PROPERTY_TYPE = "type"
    private const val PROPERTY_ITEM_ID = "item_id"

    // -----------------------------------------------------------------------
    // Frozen literals — the positive-integer schema
    //
    // Both `id` and `item_id` are `ms/PositiveInt`
    // (`src/metabase/bookmarks/api.clj:23,52,68`), whose JSON-schema form is
    // `{"type": "integer", "minimum": 1}` carrying this description.
    // -----------------------------------------------------------------------

    private const val POSITIVE_INT_DESCRIPTION = "value must be an integer greater than zero."
    private const val POSITIVE_INT_MINIMUM = 1

    // -----------------------------------------------------------------------
    // Frozen literals — the response object
    // -----------------------------------------------------------------------

    private const val STATUS_SUCCESS = "2XX"
    private const val STATUS_CLIENT_ERROR = "4XX"
    private const val STATUS_SERVER_ERROR = "5XX"
    private const val RESPONSE_SUCCESS = "Successful response"
    private const val RESPONSE_CLIENT_ERROR = "Client error response"
    private const val RESPONSE_SERVER_ERROR = "Server error response"

    /**
     * The `responses` object, identical on all four operations.
     *
     * Ported from `default-response-schema`
     * (`src/metabase/api/macros/defendpoint/open_api.clj:170-174`). It applies
     * unchanged because not one bookmarks endpoint declares a response schema —
     * each carries an explicit lint suppression instead
     * (`src/metabase/bookmarks/api.clj:36,47,63,79`) — so the retained generator
     * never reaches its `:response-schema` branch (`:231`).
     *
     * The status codes are `String` keys, per `::path-item.responses`
     * (`src/metabase/api/open_api.clj:270-280`), while `description` is a
     * structural key.
     */
    private val RESPONSES: Map<String, Any?> = mapOf(
        STATUS_SUCCESS to mapOf(KEY_DESCRIPTION to RESPONSE_SUCCESS),
        STATUS_CLIENT_ERROR to mapOf(KEY_DESCRIPTION to RESPONSE_CLIENT_ERROR),
        STATUS_SERVER_ERROR to mapOf(KEY_DESCRIPTION to RESPONSE_SERVER_ERROR),
    )

    // -----------------------------------------------------------------------
    // Shared fragments — parameters
    // -----------------------------------------------------------------------

    /**
     * The `model` path parameter of the create and delete operations.
     *
     * It carries NO parameter-level `description`, because `Models`
     * (`src/metabase/bookmarks/api.clj:14-17`) declares none for the
     * `schema->params*` lift to find
     * (`src/metabase/api/macros/defendpoint/open_api.clj:155-159`).
     */
    private val MODEL_PARAMETER: Map<String, Any?> = mapOf(
        KEY_IN to IN_PATH,
        KEY_NAME to PARAM_MODEL,
        KEY_REQUIRED to true,
        KEY_SCHEMA to mapOf(
            KEY_ENUM to MODEL_ENUM,
            KEY_TYPE to TYPE_STRING,
        ),
    )

    /**
     * The `id` path parameter of the create and delete operations.
     *
     * Its `description` sits at PARAMETER level rather than inside `schema`,
     * because `schema->params*` builds the parameter with
     * `(dissoc schema :optional :description)` and re-attaches the description
     * one level up (`src/metabase/api/macros/defendpoint/open_api.clj:155-159`).
     * The mirror-image case is [ORDERING_ELEMENT_SCHEMA], where the same
     * `PositiveInt` description stays INSIDE the property's schema. Reproducing
     * that asymmetry is what keeps the regenerated artifact's diff clean.
     */
    private val ID_PARAMETER: Map<String, Any?> = mapOf(
        KEY_DESCRIPTION to POSITIVE_INT_DESCRIPTION,
        KEY_IN to IN_PATH,
        KEY_NAME to PARAM_ID,
        KEY_REQUIRED to true,
        KEY_SCHEMA to mapOf(
            KEY_MINIMUM to POSITIVE_INT_MINIMUM,
            KEY_TYPE to TYPE_INTEGER,
        ),
    )

    /**
     * `model` then `id` — the order the retained generator produces, and part of
     * the contract rather than a formatting detail.
     */
    private val MODEL_AND_ID_PARAMETERS: List<Map<String, Any?>> = listOf(MODEL_PARAMETER, ID_PARAMETER)

    /**
     * The list and reorder operations take no route or query parameters, so
     * their `parameters` is present and EMPTY. `path-item` always emits the key
     * (`src/metabase/api/macros/defendpoint/open_api.clj:228`) and the committed
     * artifact records `[]` for both; omitting it would be a schema change.
     */
    private val NO_PARAMETERS: List<Map<String, Any?>> = emptyList()

    // -----------------------------------------------------------------------
    // Shared fragments — the reorder request body
    // -----------------------------------------------------------------------

    /**
     * One element of the `orderings` array.
     *
     * Ported from `BookmarkOrderings`
     * (`src/metabase/bookmarks/api.clj:19-23`): a map of `type` (the model enum)
     * and `item_id` (a positive integer), both mandatory.
     *
     * Note the two things that differ from a path parameter. The object's
     * `required` is a `List<String>` in declaration order — `type` before
     * `item_id`, per `::parameter.schema.object`
     * (`src/metabase/api/open_api.clj:148`) — and `item_id`'s description stays
     * INSIDE its schema, because only a parameter's description is lifted out
     * (see [ID_PARAMETER]).
     */
    private val ORDERING_ELEMENT_SCHEMA: Map<String, Any?> = mapOf(
        KEY_PROPERTIES to mapOf(
            PROPERTY_ITEM_ID to mapOf(
                KEY_DESCRIPTION to POSITIVE_INT_DESCRIPTION,
                KEY_MINIMUM to POSITIVE_INT_MINIMUM,
                KEY_TYPE to TYPE_INTEGER,
            ),
            PROPERTY_TYPE to mapOf(
                KEY_ENUM to MODEL_ENUM,
                KEY_TYPE to TYPE_STRING,
            ),
        ),
        KEY_REQUIRED to listOf(PROPERTY_TYPE, PROPERTY_ITEM_ID),
        KEY_TYPE to TYPE_OBJECT,
    )

    /**
     * The reorder operation's `requestBody`, ported from the body schema
     * `[:map [:orderings BookmarkOrderings]]`
     * (`src/metabase/bookmarks/api.clj:84-85`).
     *
     * There is deliberately no `required` key at requestBody level: `path-item`
     * emits `{:content {ctype {:schema ...}}}` and nothing else
     * (`src/metabase/api/macros/defendpoint/open_api.clj:230`), and
     * `::path-item.request-body` admits only `content`
     * (`src/metabase/api/open_api.clj:263-268`). The single media type is JSON
     * because the endpoint is not multipart (`:214-216`).
     */
    private val ORDERING_REQUEST_BODY: Map<String, Any?> = mapOf(
        KEY_CONTENT to mapOf(
            MEDIA_TYPE_JSON to mapOf(
                KEY_SCHEMA to mapOf(
                    KEY_PROPERTIES to mapOf(
                        PROPERTY_ORDERINGS to mapOf(
                            KEY_ITEMS to ORDERING_ELEMENT_SCHEMA,
                            KEY_TYPE to TYPE_ARRAY,
                        ),
                    ),
                    KEY_REQUIRED to listOf(PROPERTY_ORDERINGS),
                    KEY_TYPE to TYPE_OBJECT,
                ),
            ),
        ),
    )

    // -----------------------------------------------------------------------
    // The four endpoints, as descriptors
    //
    // Declared after the fragments they reference: an object's properties are
    // initialized in declaration order, so a descriptor placed above
    // `ORDERING_REQUEST_BODY` or `MODEL_AND_ID_PARAMETERS` would capture null.
    // -----------------------------------------------------------------------

    /**
     * Everything that varies between the four operations.
     *
     * One descriptor per `defendpoint` form in `src/metabase/bookmarks/api.clj`,
     * which keeps [operation] free of a long parameter list and makes the four
     * endpoints readable as a table against the retained source.
     *
     * @property method the lower-case method token; also the method key.
     * @property localPath the route path relative to the mount point, in
     *   OpenAPI brace form.
     * @property description the endpoint's docstring, verbatim.
     * @property parameters route parameters in contract order; empty, never
     *   absent, where the endpoint takes none.
     * @property requestBody `null` for every endpoint that declares no body
     *   schema, in which case no `requestBody` key is emitted at all.
     */
    private class Endpoint(
        val method: String,
        val localPath: String,
        val description: String,
        val parameters: List<Map<String, Any?>>,
        val requestBody: Map<String, Any?>? = null,
    )

    /** `GET /` — `src/metabase/bookmarks/api.clj:37-42`. */
    private val LIST_ENDPOINT = Endpoint(
        method = METHOD_GET,
        localPath = LOCAL_PATH_LIST,
        description = DESCRIPTION_LIST,
        parameters = NO_PARAMETERS,
    )

    /** `PUT /ordering` — `src/metabase/bookmarks/api.clj:80-87`. */
    private val REORDER_ENDPOINT = Endpoint(
        method = METHOD_PUT,
        localPath = LOCAL_PATH_ORDERING,
        description = DESCRIPTION_REORDER,
        parameters = NO_PARAMETERS,
        requestBody = ORDERING_REQUEST_BODY,
    )

    /** `POST /:model/:id` — `src/metabase/bookmarks/api.clj:48-58`. */
    private val CREATE_ENDPOINT = Endpoint(
        method = METHOD_POST,
        localPath = LOCAL_PATH_ITEM,
        description = DESCRIPTION_CREATE,
        parameters = MODEL_AND_ID_PARAMETERS,
    )

    /** `DELETE /:model/:id` — `src/metabase/bookmarks/api.clj:64-74`. */
    private val DELETE_ENDPOINT = Endpoint(
        method = METHOD_DELETE,
        localPath = LOCAL_PATH_ITEM,
        description = DESCRIPTION_DELETE,
        parameters = MODEL_AND_ID_PARAMETERS,
    )

    // -----------------------------------------------------------------------
    // Derivations — the retained generator's algorithm, reproduced
    // -----------------------------------------------------------------------

    /**
     * Removes ONE trailing slash, if present.
     *
     * The Kotlin equivalent of `strip-trailing-slash`,
     * `(str/replace s #"/$" "")`
     * (`src/metabase/api/macros/defendpoint/open_api.clj:250-253`). Its real
     * work is collapsing the list endpoint's `"/"` local path: for the mount
     * point `"/api/bookmark"` the concatenation is `"/api/bookmark/"` and the
     * emitted path is `"/api/bookmark"`.
     *
     * It removes one slash and no more, and nothing else normalizes the prefix.
     * A prefix that already ends in a slash therefore yields the doubled
     * separator the retained generator yields — `"/api/bookmark/"` gives
     * `"/api/bookmark/"`, `"/api/bookmark//ordering"` and
     * `"/api/bookmark//{model}/{id}"`, verified by running the retained
     * generator with that prefix. That fidelity is the point: production never
     * passes such a prefix, and inventing a tidier answer for it would be a
     * behavioural difference with no source to justify it.
     */
    private fun stripTrailingSlash(path: String): String =
        if (path.endsWith(PATH_SEPARATOR)) path.dropLast(1) else path

    /**
     * The emitted path for a route: prefix and local path joined, then stripped.
     *
     * `src/metabase/api/macros/defendpoint/open_api.clj:265-266`.
     */
    private fun fullPath(prefix: String, localPath: String): String = stripTrailingSlash(prefix + localPath)

    /**
     * The `operationId`: the method name followed by the full path with `{` and
     * `}` removed and every `/` turned into `-`.
     *
     * Ported from `path->operation-id`
     * (`src/metabase/api/macros/defendpoint/open_api.clj:45-51`). For the
     * production prefix this yields exactly the four frozen ids the committed
     * artifact records — `get-api-bookmark`, `put-api-bookmark-ordering`,
     * `post-api-bookmark-model-id` and `delete-api-bookmark-model-id`.
     *
     * @param method one of the lower-case method tokens declared above, which
     *   are already the form `(name method)` produces, so no case conversion is
     *   applied — the retained function applies none either.
     */
    private fun operationId(method: String, fullPath: String): String =
        method +
            fullPath
                .filterNot { character -> character == OPENING_BRACE || character == CLOSING_BRACE }
                .replace(PATH_SEPARATOR, OPERATION_ID_SEPARATOR)

    /**
     * The `summary`: the upper-cased method, a space, then the full path.
     *
     * Ported from `src/metabase/api/macros/defendpoint/open_api.clj:226`, whose
     * `u/upper-case-en` upper-cases in a fixed locale so the result cannot vary
     * with the JVM default. Kotlin's no-argument [String.uppercase] has exactly
     * that property — it is defined to be locale-independent — so no explicit
     * locale argument is needed, and none is imported.
     */
    private fun summary(method: String, fullPath: String): String = "${method.uppercase()} $fullPath"

    /**
     * Assembles one OpenAPI Operation Object.
     *
     * The key set matches `path-item`
     * (`src/metabase/api/macros/defendpoint/open_api.clj:225-232`) plus the
     * `tags` the surrounding `open-api-spec` attaches (`:269`), and nothing
     * else: `description`, `operationId`, `parameters`, `responses`, `summary`
     * and `tags` always, `requestBody` only where the endpoint declares a body
     * schema. `deprecated` never appears, because no bookmarks endpoint is
     * flagged deprecated and the closed root schema would reject an
     * unrecognized key.
     *
     * @param prefix the mount point — the value of `tags`, and NOT the full path.
     * @param fullPath the emitted path; drives `operationId` and `summary`.
     * @param endpoint everything that varies between the four operations.
     */
    private fun operation(prefix: String, fullPath: String, endpoint: Endpoint): Map<String, Any?> = buildMap {
        put(KEY_OPERATION_ID, operationId(endpoint.method, fullPath))
        put(KEY_SUMMARY, summary(endpoint.method, fullPath))
        put(KEY_DESCRIPTION, endpoint.description)
        put(KEY_PARAMETERS, endpoint.parameters)
        put(KEY_RESPONSES, RESPONSES)
        endpoint.requestBody?.let { body -> put(KEY_REQUEST_BODY, body) }
        put(KEY_TAGS, listOf(prefix))
    }
}
