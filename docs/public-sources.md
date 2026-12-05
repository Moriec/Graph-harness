# Read-only research tools

Grant each name separately in a node's permissions.

| Tool | Input | Result |
| --- | --- | --- |
| `web_search` | `query` | Up to six titles and HTTP(S) links from Bing RSS. An empty feed and an unavailable provider have distinct statuses. |
| `github_read` | `url` | Title, repository, status and canonical URL for an issue or PR in the project's selected repository. |
| `market_compare` | `query` | US digital PC game listings matching the exact title on Steam and GOG, with USD price, link, retrieval time and availability for each store. Bundles, platforms and entitlements can differ between storefronts. |

To enable GitHub reads, set `HARNESS_GITHUB_REPOS_FILE` to an operator-owned JSON file mapping project IDs to `owner/repository`. Public repositories work anonymously. For authorized private repositories, supply a read-only token through `HARNESS_GITHUB_READ_TOKEN` to the Java service. The client sends it only to the GitHub API and declines redirects.

Run `HARNESS_PUBLIC_LIVE=1 mvn -f backend/pom.xml -Dtest=PublicSourcesTest test` to replay the live session checks. The default tests use deterministic provider replies.
