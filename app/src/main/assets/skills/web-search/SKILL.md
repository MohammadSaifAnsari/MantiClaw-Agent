# web-search

Search the web using Google, Bing, or DuckDuckGo and summarize results.

- Search for "best pizza near me"
- Look up "quantum computing explained"
- Find current Bitcoin price

## Usage
`skill:web-search(<query>)`

The argument is the search query string.

## Behavior
1. Launch Chrome (com.android.chrome) or default browser
2. Tap the address/search bar
3. Type the query and press enter/search
4. Wait for results to load
5. Read the top 3-5 results via accessibility tree or screenshot+VLM
6. Summarize the findings for the user

## Loop budget
- Up to 10 steps
- Use wait_for_element("search results") after submitting query

## Notes
- Prefer Chrome for consistent a11y tree structure
- For complex queries, consider breaking into multiple searches
- Results may include ads — focus on organic results
- Only use this skill for general web search; for app-specific search, use app-search