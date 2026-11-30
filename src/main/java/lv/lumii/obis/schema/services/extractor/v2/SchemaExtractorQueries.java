package lv.lumii.obis.schema.services.extractor.v2;

import lombok.Getter;

import javax.annotation.Nonnull;

public enum SchemaExtractorQueries {

    FIND_CLASSES(
            "SELECT DISTINCT ?class WHERE { ?x <classificationProperty> ?class. }", QueryType.LARGE
    ),
    FIND_CLASSES_WITH_INSTANCE_COUNT(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE { ?x <classificationProperty> ?class. } GROUP BY ?class", QueryType.LARGE
    ),
    FIND_CLASSES_WITH_INSTANCE_COUNT_DISTINCT(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?class WHERE { ?x <classificationProperty> ?class. } } } GROUP BY ?class", QueryType.LARGE
    ),
    FIND_INSTANCE_COUNT_FOR_CLASS(
            "SELECT (COUNT(?x) as ?instances) WHERE { ?x <classificationProperty> <classA>. }", QueryType.LARGE
    ),
    FIND_INSTANCE_COUNT_FOR_CLASS_DISTINCT(
            "SELECT (COUNT(DISTINCT ?x) as ?instances) WHERE { ?x <classificationProperty> <classA>. }", QueryType.LARGE
    ),

    COUNT_INCOMING_TRIPLES_FOR_CLASSES(
            "SELECT ?class (COUNT(*) AS ?instances) WHERE { <classValuesClause> ?x <classificationProperty> ?class . ?s ?p ?x . } GROUP BY ?class", QueryType.LARGE
    ),
    COUNT_INCOMING_TRIPLES_FOR_CLASS(
            "SELECT (COUNT(*) AS ?instances) WHERE { ?x <classificationProperty> <class> . ?s ?p ?x . }", QueryType.SMALL
    ),

    FIND_INTERSECTION_CLASSES_FOR_KNOWN_CLASS(
            "SELECT ?classB (COUNT(?x) as ?instances) WHERE { <valuesClause> " + "\n\t"
                    + "?x <classificationPropertyA> ?classA." + "\n\t"
                    + "?x <classificationPropertyB> ?classB." + "\n\t"
                    + "FILTER (?classA = <sourceClass>)" + "\n\t"
                    + "FILTER (?classA != ?classB)" + "\n"
                    + "} GROUP BY ?classB", QueryType.LARGE
    ),
    FIND_INTERSECTION_CLASSES_FOR_KNOWN_CLASS_DISTINCT(
            "SELECT ?classB (COUNT(DISTINCT ?x) as ?instances) WHERE { <valuesClause> " + "\n\t"
                    + "?x <classificationPropertyA> ?classA." + "\n\t"
                    + "?x <classificationPropertyB> ?classB." + "\n\t"
                    + "FILTER (?classA = <sourceClass>)" + "\n\t"
                    + "FILTER (?classA != ?classB)" + "\n"
                    + "} GROUP BY ?classB", QueryType.LARGE
    ),

    CHECK_CLASS_INTERSECTION(
            "SELECT (COUNT(?x) as ?instances) where {?x <classificationPropertyA> <classA>. ?x <classificationPropertyB> <classB>}", QueryType.SMALL
    ),
    CHECK_CLASS_INTERSECTION_DISTINCT(
            "SELECT (COUNT(DISTINCT ?x) as ?instances) where {?x <classificationPropertyA> <classA>. ?x <classificationPropertyB> <classB>}", QueryType.SMALL
    ),

    CHECK_CLASS_INTERSECTION_PLAIN(
            "SELECT ?x where { ?x <classificationPropertyA> <classA>. ?x <classificationPropertyB> <classB> } LIMIT 1", QueryType.SMALL
    ),

    CHECK_SUPERCLASS(
            "SELECT ?x WHERE { ?x <classificationPropertyA> <classA>. OPTIONAL { ?x <classificationPropertyB> ?value. FILTER (?value = <classB>) } FILTER (!BOUND(?value)) } LIMIT 1 ", QueryType.SMALL
    ),

    FIND_TRIPLE_COUNT_FOR_PROPERTY(
            "SELECT (COUNT(?x) as ?instances) WHERE { ?x <property> ?y. }", QueryType.LARGE
    ),
    FIND_TRIPLE_COUNT_FOR_PROPERTY_DISTINCT(
            "SELECT (COUNT(*) as ?instances) WHERE {{SELECT DISTINCT ?x ?y WHERE { ?x <property> ?y. }}}", QueryType.LARGE
    ),

    FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT(
            "SELECT ?dataType (COUNT(?value) as ?instances) WHERE { ?x <property> ?value. FILTER(isLiteral(?value)). BIND (datatype(?value) as ?dataType). } GROUP BY ?dataType", QueryType.LARGE
    ),
    FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_DISTINCT(
            "SELECT ?dataType (COUNT(?value) as ?instances) WHERE { { SELECT DISTINCT ?x ?value ?dataType WHERE {?x <property> ?value. FILTER(isLiteral(?value)). BIND (datatype(?value) as ?dataType). }}} GROUP BY ?dataType", QueryType.LARGE
    ),
    FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_WITH_LIMITS(
            "SELECT ?dataType (COUNT(?value) as ?instances) WHERE { SELECT ?x ?value ?dataType WHERE {?x <property> ?value. FILTER(isLiteral(?value)). BIND (datatype(?value) as ?dataType) } LIMIT <limit> } GROUP BY ?dataType", QueryType.LARGE
    ),
    FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_WITH_LIMITS_DISTINCT(
            "SELECT ?dataType (COUNT(?value) as ?instances) WHERE { {SELECT DISTINCT ?x ?value ?dataType WHERE {?x <property> ?value. FILTER(isLiteral(?value)). BIND (datatype(?value) as ?dataType) } LIMIT <limit> }} GROUP BY ?dataType", QueryType.LARGE
    ),
    FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE(
            "SELECT ?dataType (COUNT(?value) as ?instances) WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?value. FILTER(isLiteral(?value)). BIND (datatype(?value) as ?dataType). } GROUP BY ?dataType", QueryType.SMALL
    ),
    FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE_DISTINCT(
            "SELECT ?dataType (COUNT(?value) as ?instances) WHERE { {SELECT DISTINCT ?x ?value ?dataType WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?value. FILTER(isLiteral(?value)). BIND (datatype(?value) as ?dataType). }}} GROUP BY ?dataType", QueryType.SMALL
    ),
    FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE_WITH_LIMITS(
            "SELECT ?dataType (COUNT(?value) as ?instances) WHERE { SELECT ?x ?value ?dataType WHERE {?x <classificationProperty> <sourceClass>. ?x <property> ?value. FILTER(isLiteral(?value)). BIND (datatype(?value) as ?dataType) } LIMIT <limit> } GROUP BY ?dataType", QueryType.SMALL
    ),
    FIND_PROPERTY_DATA_TYPE_WITH_TRIPLE_COUNT_FOR_SOURCE_WITH_LIMITS_DISTINCT(
            "SELECT ?dataType (COUNT(?value) as ?instances) WHERE { { SELECT DISTINCT ?x ?value ?dataType WHERE {?x <classificationProperty> <sourceClass>. ?x <property> ?value. FILTER(isLiteral(?value)). BIND (datatype(?value) as ?dataType) } LIMIT <limit> }} GROUP BY ?dataType", QueryType.SMALL
    ),
    FIND_PROPERTY_DATA_TYPE_LANG_STRING(
            "SELECT (COUNT(?value) as ?instances) WHERE { ?x <property> ?value. FILTER (lang(?value) != \"\") }", QueryType.LARGE
    ),
    FIND_PROPERTY_DATA_TYPE_LANG_STRING_DISTINCT(
            "SELECT (COUNT(?value) as ?instances) WHERE { { SELECT DISTINCT ?x ?value WHERE { ?x <property> ?value. FILTER (lang(?value) != \"\") }} }", QueryType.LARGE
    ),
    FIND_PROPERTY_DATA_TYPE_LANG_STRING_WITH_LIMITS(
            "SELECT (COUNT(?value) as ?instances) WHERE { { SELECT ?x ?value WHERE {?x <property> ?value.} LIMIT <limit> } FILTER (lang(?value) != \"\") }", QueryType.LARGE
    ),
    FIND_PROPERTY_DATA_TYPE_LANG_STRING_WITH_LIMITS_DISTINCT(
            "SELECT (COUNT(?value) as ?instances) WHERE { { SELECT DISTINCT ?x ?value WHERE {?x <property> ?value.} LIMIT <limit> } FILTER (lang(?value) != \"\") }", QueryType.LARGE
    ),
    FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE(
            "SELECT (COUNT(?value) as ?instances) WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?value. FILTER (lang(?value) != \"\") }", QueryType.SMALL
    ),
    FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE_DISTINCT(
            "SELECT (COUNT(?value) as ?instances) WHERE { { SELECT DISTINCT ?x ?value WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?value. FILTER (lang(?value) != \"\") }}}", QueryType.SMALL
    ),
    FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE_WITH_LIMITS(
            "SELECT (COUNT(?value) as ?instances) WHERE { { SELECT ?x ?value WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?value. } LIMIT <limit> } FILTER (lang(?value) != \"\") }", QueryType.SMALL
    ),
    FIND_PROPERTY_DATA_TYPE_LANG_STRING_FOR_SOURCE_WITH_LIMITS_DISTINCT(
            "SELECT (COUNT(?value) as ?instances) WHERE { { SELECT DISTINCT ?x ?value WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?value. } LIMIT <limit> } FILTER (lang(?value) != \"\") }", QueryType.SMALL
    ),

    FIND_PROPERTY_MAX_CARDINALITY(
            "SELECT ?x WHERE { ?x <property> ?value1. ?x <property> ?value2. FILTER (?value1 != ?value2) } LIMIT 1", QueryType.LARGE
    ),

    FIND_PROPERTY_MAX_CARDINALITY_FOR_SOURCE(
            "SELECT ?x WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?value1. ?x <property> ?value2. FILTER (?value1 != ?value2) } LIMIT 1", QueryType.SMALL
    ),

    FIND_INVERSE_PROPERTY_MAX_CARDINALITY(
            "SELECT ?y WHERE { ?x1 <property> ?y. ?x2 <property> ?y. FILTER (?x1 != ?x2) } LIMIT 1", QueryType.LARGE
    ),

    FIND_INVERSE_PROPERTY_MAX_CARDINALITY_FOR_TARGET(
            "SELECT ?y WHERE { ?y <classificationProperty> <targetClass>. ?x1 <property> ?y. ?x2 <property> ?y. FILTER (?x1 != ?x2) } LIMIT 1", QueryType.SMALL
    ),

    FIND_PROPERTY_MIN_CARDINALITY(
            "SELECT ?x WHERE { ?x <classificationProperty> <sourceClass>. OPTIONAL { ?x ?prop ?value. FILTER (?prop = <property>) } FILTER (!BOUND(?prop)) } LIMIT 1 ", QueryType.SMALL
    ),

    FIND_INVERSE_PROPERTY_MIN_CARDINALITY(
            "SELECT ?y WHERE { ?y <classificationProperty> <targetClass>. OPTIONAL { ?x ?prop ?y. FILTER (?prop = <property>) } FILTER (!BOUND(?prop)) } LIMIT 1 ", QueryType.SMALL
    ),

    FIND_PROPERTY_FOLLOWERS(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x where { [] <property> ?x } } ?x ?p2 [] } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_FOLLOWERS_DISTINCT(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x ?p2 ?y WHERE { { SELECT DISTINCT ?x where { [] <property> ?x } }  ?x ?p2 ?y } } } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_FOLLOWERS_WITH_LIMITS(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x where { [] <property> ?x . <objectFilter> } LIMIT <limit> } ?x ?p2 [] } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_FOLLOWERS_WITH_LIMITS_DISTINCT(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?p2 ?y WHERE { <valuesClause> { SELECT DISTINCT ?x where {[] <property> ?x . <objectFilter> } LIMIT <limit> } ?x ?p2 ?y } } } GROUP BY ?p2", QueryType.LARGE
    ),
    CHECK_PROPERTY_FOLLOWER_TRIPLES(
          "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x where { [] <property> ?x } } ?x <property2> [] }", QueryType.LARGE
    ),
    CHECK_PROPERTY_FOLLOWER(
         "SELECT * WHERE { [] <property> ?x. ?x <property2> [] } LIMIT 1", QueryType.SMALL
    ),
    CHECK_PROPERTY_FOLLOWER_TRIPLES_LIMITS(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x where { [] <property> ?x } LIMIT <limit>} ?x <property2> [] }", QueryType.SMALL
    ),

    FIND_PROPERTY_OUTGOING_PROPERTIES(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x WHERE { ?x <property> [] } } ?x ?p2 [] } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_OUTGOING_PROPERTIES_DISTINCT(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x ?p2 ?y WHERE { { SELECT DISTINCT ?x WHERE { ?x <property> [] } }  ?x ?p2 ?y } } } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_OUTGOING_PROPERTIES_WITH_LIMITS(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x WHERE { ?x <property> [] } LIMIT <limit> } ?x ?p2 [] } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_OUTGOING_PROPERTIES_WITH_LIMITS_DISTINCT(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?p2 ?y WHERE { <valuesClause> { SELECT DISTINCT ?x WHERE { ?x <property> [] } LIMIT <limit> } ?x ?p2 ?y } } } GROUP BY ?p2", QueryType.LARGE
    ),
    CHECK_PROPERTY_OUTGOING_PROPERTY_TRIPLES(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x WHERE { ?x <property> [] } } ?x <property2> [] }", QueryType.LARGE
    ),
    CHECK_PROPERTY_OUTGOING_PROPERTY(
            "SELECT * WHERE { ?x <property> [] . ?x <property2> [] } LIMIT 1", QueryType.SMALL
    ),
    CHECK_PROPERTY_OUTGOING_PROPERTY_TRIPLES_LIMITS(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x WHERE { ?x <property> [] } LIMIT <limit>} ?x <property2> [] }", QueryType.SMALL
    ),

    FIND_PROPERTY_INCOMING_PROPERTIES(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x WHERE { [] <property> ?x . <objectFilter> } } [] ?p2 ?x } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_INCOMING_PROPERTIES_DISTINCT(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x ?p2 ?y WHERE { { SELECT DISTINCT ?x WHERE { [] <property> ?x . <objectFilter> } }  ?y ?p2 ?x } } } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_INCOMING_PROPERTIES_WITH_LIMITS(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x WHERE { [] <property> ?x . <objectFilter> } LIMIT <limit> } [] ?p2 ?x } GROUP BY ?p2", QueryType.LARGE
    ),
    FIND_PROPERTY_INCOMING_PROPERTIES_WITH_LIMITS_DISTINCT(
            "SELECT ?p2 (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?p2 ?y WHERE { <valuesClause> { SELECT DISTINCT ?x WHERE { [] <property> ?x . <objectFilter> } LIMIT <limit> } ?y ?p2 ?x } } } GROUP BY ?p2", QueryType.LARGE
    ),
    CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_NONLITERAL(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x WHERE { [] <property> ?x . <objectFilter>} } [] <property2> ?x }", QueryType.LARGE
    ),
    CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x WHERE { [] <property> ?x . } } [] <property2> ?x }", QueryType.LARGE
    ),
    CHECK_PROPERTY_INCOMING_PROPERTY_NONLITERAL(
            "SELECT * WHERE { [] <property> ?x . <objectFilter> [] <property2> ?x } LIMIT 1", QueryType.SMALL
    ),
    CHECK_PROPERTY_INCOMING_PROPERTY(
            "SELECT * WHERE { [] <property> ?x . [] <property2> ?x } LIMIT 1", QueryType.SMALL
    ),
    CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_LIMITS(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x WHERE { [] <property> ?x . FILTER(!isLiteral(?x))} LIMIT <limit>} [] <property2> ?x }", QueryType.SMALL
    ),

    FIND_PROPERTY_SUBJECTS_INSTANCES_FOR_RELATIONS(
            "SELECT DISTINCT ?x WHERE { ?x <property> ?y . <instanceFilter> } <limitClause>", QueryType.LARGE
    ),
    FIND_PROPERTY_OBJECTS_INSTANCES_FOR_RELATIONS(
            "SELECT DISTINCT ?x WHERE { ?y <property> ?x . <objectFilter> <instanceFilter> } <limitClause>", QueryType.LARGE
    ),
    CHECK_PROPERTY_OUTGOING_PROPERTY_TRIPLES_DISTINCT(
            "SELECT (COUNT(*) as ?instances) WHERE { { SELECT DISTINCT ?x ?y WHERE { { SELECT DISTINCT ?x WHERE { ?x <property> [] } } ?x <property2> ?y } } }", QueryType.LARGE
    ),
    CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_DISTINCT_NONLITERAL(
            "SELECT (COUNT(*) as ?instances) WHERE { { SELECT DISTINCT ?x ?y WHERE { { SELECT DISTINCT ?x WHERE { [] <property> ?x . <objectFilter> } } ?y <property2> ?x } } }", QueryType.LARGE
    ),
    CHECK_PROPERTY_INCOMING_PROPERTY_TRIPLES_DISTINCT(
            "SELECT (COUNT(*) as ?instances) WHERE { { SELECT DISTINCT ?x ?y WHERE { { SELECT DISTINCT ?x WHERE { [] <property> ?x . } } ?y <property2> ?x } } }", QueryType.LARGE
    ),
    CHECK_PROPERTY_FOLLOWER_TRIPLES_DISTINCT(
            "SELECT (COUNT(*) as ?instances) WHERE { { SELECT DISTINCT ?x ?y WHERE { { SELECT DISTINCT ?x WHERE { [] <property> ?x } } ?x <property2> ?y } } }", QueryType.LARGE
    ),

    FIND_PROPERTIES(
            "SELECT DISTINCT ?property WHERE {?x ?property ?y}", QueryType.LARGE
    ),
    FIND_PROPERTIES_WITH_TRIPLE_COUNT(
            "SELECT ?property (COUNT(?x) as ?instances) WHERE {?x ?property ?y} GROUP BY ?property", QueryType.LARGE
    ),
    FIND_PROPERTIES_WITH_TRIPLE_COUNT_DISTINCT(
            "SELECT ?property (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?property ?y WHERE { ?x ?property ?y } } } GROUP BY ?property", QueryType.LARGE
    ),
    FIND_PROPERTIES_FOR_CLASS(
            "SELECT DISTINCT ?property WHERE { { SELECT ?x ?property ?y WHERE { ?x <classificationProperty> <sourceClass> . ?x ?property ?y . } } }", QueryType.LARGE
    ),
    FIND_PROPERTIES_FOR_CLASS_WITH_LIMIT(
            "SELECT DISTINCT ?property WHERE { { SELECT ?x WHERE { ?x <classificationProperty> <sourceClass> } LIMIT <limit> } ?x ?property ?y }", QueryType.LARGE
    ),

    FIND_INCOMING_PROPERTIES_FOR_CLASS(
            "SELECT DISTINCT ?property WHERE { ?y <classificationProperty> <targetClass> . ?x ?property ?y . }", QueryType.LARGE
    ),
    FIND_INCOMING_PROPERTIES_FOR_CLASS_WITH_LIMIT(
            "SELECT DISTINCT ?property WHERE { { SELECT ?y WHERE { ?y <classificationProperty> <targetClass> } LIMIT <limit> } ?x ?property ?y }", QueryType.LARGE
    ),

    FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE {<classValuesClause> ?x <property> ?y. ?x <classificationProperty> ?class. } GROUP BY ?class", QueryType.LARGE
    ),
    FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_DISTINCT(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?y ?class WHERE { <classValuesClause> ?x <property> ?y. ?x <classificationProperty> ?class. }}} GROUP BY ?class", QueryType.LARGE
    ),
    FIND_PROPERTY_SOURCES_WITHOUT_TRIPLE_COUNT(
            "SELECT DISTINCT ?class WHERE {<classValuesClause> ?x <property> ?y. ?x <classificationProperty> ?class. }", QueryType.LARGE
    ),
    FIND_PROPERTY_SOURCE_TRIPLE_COUNT(
            "SELECT (COUNT(?x) as ?instances) WHERE {?x <property> ?y. ?x <classificationProperty> <sourceClass>. }", QueryType.SMALL
    ),
    FIND_PROPERTY_SOURCE_TRIPLE_COUNT_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?y WHERE {?x <property> ?y. ?x <classificationProperty> <sourceClass>. }}}", QueryType.SMALL
    ),
    FIND_PROPERTY_SOURCE_TRIPLE_COUNT_WITH_LIMITS(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT ?x WHERE {?x <classificationProperty> <sourceClass>. } LIMIT <limit> } ?x <property> ?y. }", QueryType.SMALL
    ),
    FIND_PROPERTY_SOURCE_TRIPLE_COUNT_WITH_LIMITS_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y WHERE {{ SELECT DISTINCT ?x WHERE {?x <classificationProperty> <sourceClass>. } LIMIT <limit> } ?x <property> ?y. }}}", QueryType.SMALL
    ),

    CHECK_CLASS_AS_PROPERTY_SOURCE(
            "SELECT ?x WHERE {?x <property> ?y. ?x <classificationProperty> <sourceClass>. } LIMIT 1", QueryType.SMALL
    ),
    FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS(
            "SELECT ?property (COUNT(?x) as ?instances) WHERE { <valuesClause> ?x <classificationProperty> <sourceClass> . ?x ?property ?y . } GROUP BY ?property", QueryType.LARGE
    ),
    FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS(
            "SELECT ?property (COUNT(?x) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?x WHERE { ?x <classificationProperty> <sourceClass> } LIMIT <limit> } ?x ?property ?y . } GROUP BY ?property", QueryType.LARGE
    ),

    FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE {<classValuesClause> ?x <property> ?y. ?y <classificationProperty> ?class. } GROUP BY ?class", QueryType.LARGE
    ),
    FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_DISTINCT(
            "SELECT ?class (COUNT(?y) as ?instances) WHERE { {SELECT DISTINCT ?x ?y ?class WHERE {<classValuesClause> ?x <property> ?y. ?y <classificationProperty> ?class. }}} GROUP BY ?class", QueryType.LARGE
    ),
    FIND_PROPERTY_TARGETS_WITHOUT_TRIPLE_COUNT(
            "SELECT DISTINCT ?class WHERE {<classValuesClause> ?x <property> ?y. ?y <classificationProperty> ?class. } ", QueryType.LARGE
    ),
    FIND_PROPERTY_TARGET_TRIPLE_COUNT(
            "SELECT (COUNT(?x) as ?instances) WHERE {?x <property> ?y. ?y <classificationProperty> <targetClass>. }", QueryType.SMALL
    ),
    FIND_PROPERTY_TARGET_TRIPLE_COUNT_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y WHERE { ?x <property> ?y. ?y <classificationProperty> <targetClass>. }}}", QueryType.SMALL
    ),
    FIND_PROPERTY_TARGET_TRIPLE_COUNT_WITH_LIMITS(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT ?y WHERE {?y <classificationProperty> <targetClass>. } LIMIT <limit> } ?x <property> ?y. }", QueryType.SMALL
    ),
    FIND_PROPERTY_TARGET_TRIPLE_COUNT_WITH_LIMITS_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { SELECT DISTINCT ?x ?y WHERE {{ SELECT DISTINCT ?y WHERE {?y <classificationProperty> <targetClass>. } LIMIT <limit> } ?x <property> ?y. }}", QueryType.SMALL
    ),

    CHECK_CLASS_AS_PROPERTY_TARGET(
            "SELECT ?y WHERE {?x <property> ?y. ?y <classificationProperty> <targetClass>. } LIMIT 1", QueryType.SMALL
    ),

    FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS(
            "SELECT ?property (COUNT(?y) as ?instances) WHERE { <valuesClause> ?y <classificationProperty> <targetClass> . ?x ?property ?y . } GROUP BY ?property", QueryType.LARGE
    ),
    FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS(
            "SELECT ?property (COUNT(?y) as ?instances) WHERE { <valuesClause> { SELECT DISTINCT ?y WHERE { ?y <classificationProperty> <targetClass> } LIMIT <limit> } ?x ?property ?y . } GROUP BY ?property", QueryType.LARGE
    ),

    FIND_PROPERTY_SOURCE_TARGET_PAIRS(
            "SELECT ?sourceClass ?targetClass (COUNT(?x) as ?instances) WHERE {?x <property> ?y. ?x <classificationPropertySource> ?sourceClass. ?y <classificationPropertyTarget> ?targetClass. } GROUP BY ?sourceClass ?targetClass", QueryType.LARGE
    ),
    FIND_PROPERTY_SOURCE_TARGET_PAIRS_DISTINCT(
            "SELECT ?sourceClass ?targetClass (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?y ?sourceClass ?targetClass WHERE {?x <property> ?y. ?x <classificationPropertySource> ?sourceClass. ?y <classificationPropertyTarget> ?targetClass. }}} GROUP BY ?sourceClass ?targetClass", QueryType.LARGE
    ),
    FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_SOURCE(
            "SELECT ?targetClass (COUNT(?x) as ?instances) WHERE {?x <property> ?y. ?x <classificationPropertySource> <sourceClass>. ?y <classificationPropertyTarget> ?targetClass. } GROUP BY ?targetClass", QueryType.SMALL
    ),
    FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_SOURCE_DISTINCT(
            "SELECT ?targetClass (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y ?targetClass WHERE {?x <property> ?y. ?x <classificationPropertySource> <sourceClass>. ?y <classificationPropertyTarget> ?targetClass .}}} GROUP BY ?targetClass", QueryType.SMALL
    ),
    FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_CLASSES(
            "SELECT (COUNT(?x) as ?instances) WHERE {?x <property> ?y. ?x <classificationPropertySource> <sourceClass>. ?y <classificationPropertyTarget> <targetClass>.}", QueryType.SMALL
    ),
    FIND_PROPERTY_SOURCE_TARGET_PAIRS_FOR_SPECIFIC_CLASSES_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y WHERE {?x <property> ?y. ?x <classificationPropertySource> <sourceClass>. ?y <classificationPropertyTarget> <targetClass>.}}}", QueryType.SMALL
    ),
    CHECK_PROPERTY_SOURCE_TARGET_PAIR(
            "SELECT * WHERE {?x <property> ?y. ?x <classificationPropertySource> <sourceClass>. ?y <classificationPropertyTarget> <targetClass>.} LIMIT 1", QueryType.SMALL
    ),

    COUNT_PROPERTY_URL_VALUES(
            "SELECT (COUNT(?x) as ?instances) WHERE {?x <property> ?y. FILTER(!isLiteral(?y)) }", QueryType.LARGE
    ),
    COUNT_PROPERTY_URL_VALUES_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { { SELECT DISTINCT ?x ?y WHERE {?x <property> ?y. FILTER(!isLiteral(?y)) }}}", QueryType.LARGE
    ),
    CHECK_PROPERTY_URL_VALUES(
            "SELECT ?y where {?x <property> ?y. FILTER(!isLiteral(?y)) } LIMIT 1", QueryType.LARGE
    ),
    COUNT_PROPERTY_URL_VALUES_LIMITS(
            "SELECT (COUNT(?y) AS ?sampleSize) (SUM(IF(isLiteral(?y), 0, 1)) AS ?instances) WHERE { { SELECT ?y WHERE { ?x <property> ?y } LIMIT <limit> } }", QueryType.LARGE
    ),
    FIND_PROPERTY_VALUE_TRIPLES_WITH_LIMIT(
            "SELECT ?x ?y WHERE { ?x <property> ?y } LIMIT <limit>", QueryType.SMALL
    ),
    FIND_PROPERTY_URL_VALUES_FOR_SOURCES(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE {?x <property> ?y. ?x <classificationProperty> ?class. FILTER(!isLiteral(?y))} GROUP BY ?class", QueryType.LARGE
    ),
    FIND_PROPERTY_URL_VALUES_FOR_SOURCES_DISTINCT(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y ?class WHERE {?x <property> ?y. ?x <classificationProperty> ?class. FILTER(!isLiteral(?y))}}} GROUP BY ?class", QueryType.LARGE
    ),
    COUNT_PROPERTY_URL_VALUES_FOR_SOURCE(
            "SELECT (COUNT(?x) as ?instances) WHERE {?x <classificationProperty> <sourceClass>. ?x <property> ?y. FILTER(!isLiteral(?y)) }", QueryType.SMALL
    ),
    COUNT_PROPERTY_URL_VALUES_FOR_SOURCE_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y WHERE {?x <classificationProperty> <sourceClass>. ?x <property> ?y. FILTER(!isLiteral(?y)) }}}", QueryType.SMALL
    ),
    CHECK_PROPERTY_URL_VALUES_FOR_SOURCE(
            "SELECT ?y WHERE {?x <classificationProperty> <sourceClass>. ?x <property> ?y. FILTER(!isLiteral(?y)) } LIMIT 1", QueryType.SMALL
    ),
    COUNT_PROPERTY_URL_VALUES_FOR_SOURCE_LIMITS(
            "SELECT (COUNT(?y) AS ?sampleSize) (SUM(IF(isLiteral(?y), 0, 1)) AS ?instances) WHERE { { SELECT ?y WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?y } LIMIT <limit> } }", QueryType.LARGE
    ),
    FIND_PROPERTY_VALUE_TRIPLES_FOR_SOURCE_WITH_LIMIT(
            "SELECT ?x ?y WHERE { ?x <classificationProperty> <sourceClass>. ?x <property> ?y } LIMIT <limit>", QueryType.SMALL
    ),
    COUNT_PROPERTY_LITERAL_VALUES(
            "SELECT (COUNT(?x) as ?instances) WHERE {?x <property> ?y. FILTER(isLiteral(?y)) }", QueryType.LARGE
    ),
    COUNT_PROPERTY_LITERAL_VALUES_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y WHERE {?x <property> ?y. FILTER(isLiteral(?y)) }}}", QueryType.LARGE
    ),
    CHECK_PROPERTY_LITERAL_VALUES(
            "SELECT ?y WHERE {?x <property> ?y. FILTER(isLiteral(?y))} LIMIT 1", QueryType.LARGE
    ),
    FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE {?x <property> ?y. ?x <classificationProperty> ?class. FILTER(isLiteral(?y))} GROUP BY ?class", QueryType.LARGE
    ),
    FIND_PROPERTY_LITERAL_VALUES_FOR_SOURCES_DISTINCT(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y ?class WHERE {?x <property> ?y. ?x <classificationProperty> ?class. FILTER(isLiteral(?y))}}} GROUP BY ?class", QueryType.LARGE
    ),
    COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE(
            "SELECT (COUNT(?x) as ?instances) WHERE {?x <classificationProperty> <sourceClass>. ?x <property> ?y. FILTER(isLiteral(?y)) }", QueryType.SMALL
    ),
    COUNT_PROPERTY_LITERAL_VALUES_FOR_SOURCE_DISTINCT(
            "SELECT (COUNT(?x) as ?instances) WHERE { {SELECT DISTINCT ?x ?y WHERE {?x <classificationProperty> <sourceClass>. ?x <property> ?y. FILTER(isLiteral(?y)) }}}", QueryType.SMALL
    ),
    CHECK_PROPERTY_LITERAL_VALUES_FOR_SOURCE(
            "SELECT ?y WHERE {?x <classificationProperty> <sourceClass>. ?x <property> ?y. FILTER(isLiteral(?y)) } LIMIT 1", QueryType.SMALL
    ),

    FIND_CLOSED_TARGET_FOR_PROPERTY(
            "SELECT ?x ?y WHERE { ?x <property> ?y. FILTER(!isLiteral(?y)) OPTIONAL {?y <classificationProperty> ?c} FILTER(!BOUND(?c)) } LIMIT 1", QueryType.LARGE
    ),
    FIND_CLOSED_SOURCE_FOR_PROPERTY(
            "SELECT ?x ?y WHERE { ?x <property> ?y. OPTIONAL {?x <classificationProperty> ?c} FILTER(!BOUND(?c)) } LIMIT 1", QueryType.LARGE
    ),
    FIND_CLOSED_TARGET_FOR_PROPERTY_AND_CLASS(
            "SELECT ?x ?y WHERE { ?x <classificationPropertySource> <sourceClass>. ?x <property> ?y. FILTER(!isLiteral(?y)) OPTIONAL {?y <classificationPropertyTarget> ?c} FILTER(!BOUND(?c)) } LIMIT 1", QueryType.SMALL
    ),
    FIND_CLOSED_SOURCE_FOR_PROPERTY_AND_CLASS(
            "SELECT ?x ?y WHERE { ?y <classificationPropertyTarget> <targetClass>. ?x <property> ?y. OPTIONAL {?x <classificationPropertySource> ?c} FILTER(!BOUND(?c)) } LIMIT 1", QueryType.SMALL
    ),

    CHECK_DOMAIN_FOR_PROPERTY(
            "SELECT ?x WHERE { ?x <property> ?y. OPTIONAL {?x <classificationProperty> ?class1. FILTER (?class1 = <sourceClass>)}  FILTER(!BOUND(?class1)) } LIMIT 1", QueryType.SMALL
    ),
    CHECK_RANGE_FOR_PROPERTY(
            "SELECT ?x WHERE { ?x <property> ?y. OPTIONAL {?y <classificationProperty> ?class1. FILTER (?class1 = <targetClass>)}  FILTER(!BOUND(?class1)) } LIMIT 1", QueryType.SMALL
    ),
    CHECK_RANGE_FOR_PAIR_SOURCE(
            "SELECT ?x WHERE { ?x <property> ?y. ?x <classificationPropertySource> <sourceClass>.  OPTIONAL {?y <classificationPropertyTarget> ?class1. FILTER (?class1 = <targetClass>)}  FILTER(!BOUND(?class1)) } LIMIT 1", QueryType.SMALL
    ),
    CHECK_DOMAIN_FOR_PAIR_TARGET(
            "SELECT ?x WHERE { ?x <property> ?y. ?y <classificationPropertyTarget> <targetClass>.  OPTIONAL {?x <classificationPropertySource> ?class1. FILTER (?class1 = <sourceClass>)}  FILTER(!BOUND(?class1)) } LIMIT 1", QueryType.SMALL
    ),

    CHECK_PRINCIPAL_SOURCE(
            "SELECT ?x WHERE { ?x <property> ?y. ?x <classificationPropertySource> <sourceClass>. OPTIONAL {?x <classificationPropertyOther> ?cc. FILTER (customFilter)} FILTER (!BOUND(?cc))} LIMIT 1", QueryType.SMALL
    ),
    CHECK_PRINCIPAL_TARGET(
            "SELECT ?x WHERE { ?x <property> ?y. ?y <classificationPropertyTarget> <targetClass>. OPTIONAL {?y <classificationPropertyOther> ?cc. FILTER (customFilter)} FILTER (!BOUND(?cc))} LIMIT 1", QueryType.SMALL
    ),
    CHECK_PRINCIPAL_TARGET_FOR_SOURCE(
            "SELECT ?x ?y WHERE { ?x <classificationPropertySource> <sourceClass>. ?x <property> ?y. ?y <classificationPropertyTarget> <targetClass>. OPTIONAL {?y <classificationPropertyOther> ?cc. FILTER (customFilter)} FILTER (!BOUND(?cc))} LIMIT 1", QueryType.SMALL
    ),
    CHECK_PRINCIPAL_SOURCE_FOR_TARGET(
            "SELECT ?x ?y WHERE { ?x <classificationPropertySource> <sourceClass>. ?x <property> ?y. ?y <classificationPropertyTarget> <targetClass>. OPTIONAL {?x <classificationPropertyOther> ?cc. FILTER (customFilter)} FILTER (!BOUND(?cc))} LIMIT 1", QueryType.SMALL
    ),

    VALIDATE_BLANK_NODES_FOR_CLASS(
            "SELECT * WHERE { ?x ?p ?y. FILTER(isBlank(?x)) } LIMIT 1", QueryType.SMALL
    ),
    VALIDATE_BLANK_NODES_FOR_PROPERTY(
            "SELECT * WHERE { ?x ?p ?y. FILTER(isBlank(?y)) } LIMIT 1", QueryType.SMALL
    ),
    COUNT_BLANK_INSTANCES_FOR_CLASSES(
            "SELECT ?class (COUNT(?x) as ?instances) WHERE { ?x <classificationProperty> ?class. FILTER(isBlank(?x)) } GROUP BY ?class", QueryType.LARGE
    ),
    COUNT_BLANK_INSTANCES_FOR_CLASS(
            "SELECT (COUNT(?x) as ?instances) WHERE { ?x <classificationProperty> <class>. FILTER(isBlank(?x)) }", QueryType.SMALL
    ),
    COUNT_TARGET_BLANK_VALUES_FOR_PROPERTIES(
            "SELECT ?property (COUNT(?x) as ?instances) WHERE { <valuesClause> ?x ?property ?y. FILTER(isBlank(?y)) } GROUP BY ?property", QueryType.LARGE
    ),
    COUNT_TARGET_BLANK_VALUES_FOR_PROPERTY(
            "SELECT (COUNT(?x) as ?instances) WHERE { ?x <property> ?y. FILTER(isBlank(?y)) }", QueryType.SMALL
    ),
    COUNT_SOURCE_BLANK_VALUES_FOR_PROPERTIES(
            "SELECT ?property (COUNT(?x) as ?instances) WHERE { <valuesClause> ?x ?property ?y. FILTER(isBlank(?x)) } group by ?property", QueryType.LARGE
    ),
    COUNT_SOURCE_BLANK_VALUES_FOR_PROPERTY(
            "SELECT (COUNT(?x) as ?instances) WHERE {?x <property> ?y. FILTER(isBlank(?x)) }", QueryType.SMALL
    ),

    COUNT_DISTINCT_SUBJECTS_FOR_PROPERTIES(
           "SELECT ?property (COUNT(DISTINCT ?x) as ?instances) WHERE {?x ?property ?y} GROUP BY ?property", QueryType.LARGE
    ),
    COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY(
            "SELECT (COUNT(DISTINCT ?x) as ?instances) WHERE {?x <property> ?y}", QueryType.SMALL
    ),
    COUNT_DISTINCT_OBJECTS_FOR_PROPERTIES(
            "SELECT ?property (COUNT(DISTINCT ?y) as ?instances) WHERE {?x ?property ?y} GROUP BY ?property", QueryType.LARGE
    ),
    COUNT_DISTINCT_OBJECTS_FOR_PROPERTY(
            "SELECT (COUNT(DISTINCT ?y) as ?instances) WHERE {?x <property> ?y}", QueryType.SMALL
    ),
    COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY_SOURCES(
            "SELECT ?class (COUNT(DISTINCT ?x) as ?instances) WHERE {?x <property> ?y. ?x <classificationProperty> ?class} GROUP BY ?class", QueryType.SMALL
    ),
    COUNT_DISTINCT_SUBJECTS_FOR_PROPERTY_SOURCE(
            "SELECT (COUNT(DISTINCT ?x) as ?instances) WHERE {?x <property> ?y. ?x <classificationProperty> <sourceClass>}", QueryType.SMALL
    ),
    COUNT_DISTINCT_OBJECTS_FOR_PROPERTY_TARGETS(
            "SELECT ?class (COUNT(DISTINCT ?y) as ?instances) WHERE {?x <property> ?y. ?y <classificationProperty> ?class} GROUP BY ?class", QueryType.SMALL
    ),
    COUNT_DISTINCT_OBJECTS_FOR_PROPERTY_TARGET(
            "SELECT (COUNT(DISTINCT ?y) as ?instances) WHERE {?x <property> ?y. ?y <classificationProperty> <targetClass>}", QueryType.SMALL
    ),

    FIND_LABEL(
            "SELECT (STR(?z) as ?value) (LANG(?z) as ?language) WHERE { ?x ?y ?z. FILTER(?x = <resource1>) FILTER(?y = <resource2>) }", QueryType.SMALL
    ),
    FIND_LABEL_WITH_LANG(
            "SELECT (STR(?z) as ?value) (LANG(?z) as ?language) WHERE { ?x ?y ?z. FILTER(?x = <resource1>) FILTER(?y = <resource2>) FILTER (customFilter) }", QueryType.SMALL
    ),

    FIND_INSTANCE_NAMESPACES(
            "SELECT DISTINCT ?x WHERE {?x <classificationProperty> <classA>. } LIMIT 1000", QueryType.LARGE
    ),

    FIND_INSTANCE_NAMESPACES_FOR_CLASS(
            "SELECT ?nspace (COUNT(?subject) AS ?nsCount) WHERE { ?subject <classificationProperty> <classA>. FILTER (isIRI(?subject)) BIND(REPLACE(STR(?subject), \"(.*[/#]).*\", \"$1\") AS ?nspace) } GROUP BY ?nspace ORDER BY DESC(?nsCount)", QueryType.LARGE
    ),
    FIND_INSTANCE_NAMESPACES_FOR_CLASS_WITH_LIMIT(
            "SELECT ?nspace (COUNT(?subject) AS ?nsCount) WHERE { { SELECT ?subject WHERE { ?subject <classificationProperty> <classA>. FILTER (isIRI(?subject)) } LIMIT <limit> } BIND(REPLACE(STR(?subject), \"(.*[/#]).*\", \"$1\") AS ?nspace) } GROUP BY ?nspace ORDER BY DESC(?nsCount)", QueryType.LARGE
    ),

    FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_SUBJECTS(
            "SELECT ?nspace (COUNT(?subject) AS ?nsCount) WHERE { ?subject <property> ?object . FILTER (isIRI(?subject)) BIND(REPLACE(STR(?subject), \"(.*[/#]).*\", \"$1\") AS ?nspace)} GROUP BY ?nspace ORDER BY DESC(?nsCount)", QueryType.LARGE
    ),
    FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_SUBJECTS_WITH_LIMIT(
            "SELECT ?nspace (COUNT(?subject) AS ?nsCount) WHERE { { SELECT ?subject WHERE { ?subject <property> ?object . FILTER (isIRI(?subject)) } LIMIT <limit> } BIND(REPLACE(STR(?subject), \"(.*[/#]).*\", \"$1\") AS ?nspace)} GROUP BY ?nspace ORDER BY DESC(?nsCount)", QueryType.LARGE
    ),

    FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_OBJECTS(
            "SELECT ?nspace (COUNT(?object) AS ?nsCount) WHERE { ?subject <property> ?object . FILTER (isIRI(?object)) BIND(REPLACE(STR(?object), \"(.*[/#]).*\", \"$1\") AS ?nspace)} GROUP BY ?nspace ORDER BY DESC(?nsCount)", QueryType.LARGE
    ),
    FIND_INSTANCE_NAMESPACES_FOR_PROPERTY_OBJECTS_WITH_LIMIT(
            "SELECT ?nspace (COUNT(?object) AS ?nsCount) WHERE { { SELECT ?object WHERE { ?subject <property> ?object . FILTER (isIRI(?object)) } LIMIT <limit> } BIND(REPLACE(STR(?object), \"(.*[/#]).*\", \"$1\") AS ?nspace)} GROUP BY ?nspace ORDER BY DESC(?nsCount)", QueryType.LARGE
    ),

    FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT(
            "SELECT ?x (COUNT(*) AS ?instances) WHERE { ?x <property> ?y . } GROUP BY ?x", QueryType.LARGE
    ),

    FIND_PROPERTY_SUBJECTS_INSTANCES_WITH_TRIPLE_COUNT_DISTINCT(
            "SELECT ?x (COUNT(DISTINCT ?y) AS ?instances) WHERE { ?x <property> ?y . } GROUP BY ?x", QueryType.LARGE
    ),

    FIND_PROPERTY_OBJECTS_INSTANCES_WITH_TRIPLE_COUNT(
            "SELECT ?x (COUNT(*) AS ?instances) WHERE { ?y <property> ?x . } GROUP BY ?x", QueryType.LARGE
    ),

    FIND_PROPERTY_OBJECTS_INSTANCES_WITH_TRIPLE_COUNT_DISTINCT(
            "SELECT ?x (COUNT(DISTINCT ?y) AS ?instances) WHERE { ?y <property> ?x . } GROUP BY ?x", QueryType.LARGE
    ),

    FIND_PROPERTY_SUBJECTS_INSTANCES(
            "SELECT DISTINCT ?x WHERE { ?x <property> ?y . }", QueryType.LARGE
    ),

    FIND_PROPERTY_OBJECTS_INSTANCES(
            "SELECT DISTINCT ?x WHERE { ?y <property> ?x . }", QueryType.LARGE
    ),

    FIND_CLASS_INSTANCES(
            "SELECT DISTINCT ?x WHERE { ?x <classificationProperty> <class> . <instanceFilter> } <limitClause>", QueryType.LARGE
    ),

    FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES(
            "SELECT ?class (COUNT(*) AS ?instances) WHERE { <instanceValuesClause> <classValuesClause> ?x <property> ?y . ?x <classificationProperty> ?class . } GROUP BY ?class", QueryType.SMALL
    ),

    FIND_PROPERTY_SOURCES_WITH_TRIPLE_COUNT_FOR_INSTANCES_DISTINCT(
            "SELECT ?class (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?x ?y ?class WHERE { <instanceValuesClause> <classValuesClause> ?x <property> ?y . ?x <classificationProperty> ?class . } } } GROUP BY ?class", QueryType.SMALL
    ),

    FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES(
            "SELECT ?class (COUNT(*) AS ?instances) WHERE { <instanceValuesClause> <classValuesClause> ?y <property> ?x . ?x <classificationProperty> ?class . } GROUP BY ?class", QueryType.SMALL
    ),

    FIND_PROPERTY_TARGETS_WITH_TRIPLE_COUNT_FOR_INSTANCES_DISTINCT(
            "SELECT ?class (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?x ?y ?class WHERE { <instanceValuesClause> <classValuesClause> ?y <property> ?x . ?x <classificationProperty> ?class . } } } GROUP BY ?class", QueryType.SMALL
    ),

    FIND_CLASSES_FOR_SINGLE_INSTANCE(
            "SELECT ?class WHERE { <classValuesClause> <instance> <classificationProperty> ?class . }", QueryType.SMALL
    ),

    FIND_CLASSES_FOR_SINGLE_INSTANCE_DISTINCT(
            "SELECT DISTINCT ?class WHERE { <classValuesClause> <instance> <classificationProperty> ?class . }", QueryType.SMALL
    ),

    FIND_PROPERTY_TRIPLE_COUNT_FOR_SUBJECT_INSTANCE(
            "SELECT (COUNT(*) AS ?instances) WHERE { <instance> <property> ?y . }", QueryType.SMALL
    ),

    FIND_PROPERTY_TRIPLE_COUNT_FOR_SUBJECT_INSTANCE_DISTINCT(
            "SELECT (COUNT(DISTINCT ?y) AS ?instances) WHERE { <instance> <property> ?y . }", QueryType.SMALL
    ),

    FIND_PROPERTY_TRIPLE_COUNT_FOR_OBJECT_INSTANCE(
            "SELECT (COUNT(*) AS ?instances) WHERE { ?y <property> <instance> . }", QueryType.SMALL
    ),

    FIND_PROPERTY_TRIPLE_COUNT_FOR_OBJECT_INSTANCE_DISTINCT(
            "SELECT (COUNT(DISTINCT ?y) AS ?instances) WHERE { ?y <property> <instance> . }", QueryType.SMALL
    ),

    FIND_CLASS_MEMBERSHIP_COUNTS_FOR_INSTANCES(
            "SELECT ?class (COUNT(*) AS ?instances) WHERE { <instanceValuesClause> <classValuesClause> ?x <classificationProperty> ?class . } GROUP BY ?class", QueryType.SMALL
    ),

    FIND_CLASS_MEMBERSHIP_COUNTS_FOR_INSTANCES_DISTINCT(
            "SELECT ?class (COUNT(DISTINCT ?x) AS ?instances) WHERE { <instanceValuesClause> <classValuesClause> ?x <classificationProperty> ?class . } GROUP BY ?class", QueryType.SMALL
    ),

    FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_DISTINCT(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?x ?property ?y WHERE { <propertyValuesClause> ?x <classificationProperty> <sourceClass> . ?x ?property ?y . } } } GROUP BY ?property", QueryType.LARGE
    ),

    FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_DISTINCT(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?x ?property ?y WHERE { <propertyValuesClause> ?x <classificationProperty> <targetClass> . ?y ?property ?x . } } } GROUP BY ?property", QueryType.LARGE
    ),

    FIND_OUTGOING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS_DISTINCT(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?x ?property ?y WHERE { <propertyValuesClause> { SELECT DISTINCT ?x WHERE { ?x <classificationProperty> <sourceClass> . } LIMIT <limit> } ?x ?property ?y . } } } GROUP BY ?property", QueryType.LARGE
    ),

    FIND_INCOMING_PROPERTY_TRIPLE_COUNTS_FOR_CLASS_WITH_LIMITS_DISTINCT(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?x ?property ?y WHERE { <propertyValuesClause> { SELECT DISTINCT ?x WHERE { ?x <classificationProperty> <targetClass> . } LIMIT <limit> } ?y ?property ?x . } } } GROUP BY ?property", QueryType.LARGE
    ),

    FIND_INSTANCE_OUTGOING_PROPERTIES(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { <instanceValuesClause> <propertyValuesClause> ?x ?property ?y . } GROUP BY ?property", QueryType.SMALL
    ),

    FIND_INSTANCE_OUTGOING_PROPERTIES_DISTINCT(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?x ?property ?y WHERE { <instanceValuesClause> <propertyValuesClause> ?x ?property ?y . } } } GROUP BY ?property", QueryType.SMALL
    ),

    FIND_INSTANCE_INCOMING_PROPERTIES(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { <instanceValuesClause> <propertyValuesClause> ?y ?property ?x . } GROUP BY ?property", QueryType.SMALL
    ),

    FIND_INSTANCE_INCOMING_PROPERTIES_DISTINCT(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?x ?property ?y WHERE { <instanceValuesClause> <propertyValuesClause> ?y ?property ?x . } } } GROUP BY ?property", QueryType.SMALL
    ),

    FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { <propertyValuesClause> <instance> ?property ?y . } GROUP BY ?property", QueryType.SMALL
    ),

    FIND_SINGLE_INSTANCE_OUTGOING_PROPERTIES_DISTINCT(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?property ?y WHERE { <propertyValuesClause> <instance> ?property ?y . } } } GROUP BY ?property", QueryType.SMALL
    ),

    FIND_SINGLE_INSTANCE_INCOMING_PROPERTIES(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { <propertyValuesClause> ?y ?property <instance> . } GROUP BY ?property", QueryType.SMALL
    ),

    FIND_SINGLE_INSTANCE_INCOMING_PROPERTIES_DISTINCT(
            "SELECT ?property (COUNT(*) AS ?instances) WHERE { { SELECT DISTINCT ?property ?y WHERE { <propertyValuesClause> ?y ?property <instance> . } } } GROUP BY ?property", QueryType.SMALL
    ),

    CHECK_PROPERTY_HAS_BLANK_SUBJECTS(
            "SELECT (1 AS ?found) WHERE { ?x <property> ?y . FILTER(isBlank(?x)) } LIMIT 1", QueryType.SMALL
    ),

    CHECK_PROPERTY_HAS_BLANK_OBJECTS(
            "SELECT (1 AS ?found) WHERE { ?y <property> ?x . FILTER(isBlank(?x)) } LIMIT 1", QueryType.SMALL
    ),

    CHECK_CLASS_HAS_BLANK_INSTANCES(
            "SELECT (1 AS ?found) WHERE { ?x <classificationProperty> <class> . FILTER(isBlank(?x)) } LIMIT 1", QueryType.SMALL
    ),

    ENDPOINT_HEALTH_CHECK(
           "SELECT (\"<healthCheckToken>\" AS ?probe) WHERE {?a ?b ?c} LIMIT 1", QueryType.SMALL
    ),

    ;

    public enum QueryType {LARGE, SMALL}

    @Getter
    private final String sparqlQuery;

    @Getter
    private final QueryType queryType;

    SchemaExtractorQueries(@Nonnull String sparqlQuery, @Nonnull QueryType queryType) {
        this.sparqlQuery = sparqlQuery;
        this.queryType = queryType;
    }

}
