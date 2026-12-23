Demo data, loaded by `demo.sh setup`. The `# Security-Label:` comment in each file is the label it is loaded with, via the
`Security-Label` header, which applies to every triple in it.

Graph runs with `ROUTE_TO_NAMED_GRAPHS=true`, as CORE does with distribution lifecycles, so queries see the union of
the named graphs. Data is therefore in named graphs, one per distribution, whose states are in `graph/lifecycle.state`.
The exception is `knowledge-stray.ttl`, loaded into the default graph to show that queries never see it.

(Turtle is used for that file because RDF-ABAC doesn't apply the header's label to the default graph of a TriG upload.)
