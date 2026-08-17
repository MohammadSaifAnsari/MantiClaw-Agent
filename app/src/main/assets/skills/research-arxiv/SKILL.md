# research-arxiv

Search academic research papers on ArXiv and summarize the findings.

- Search for "reinforcement learning survey"
- Find recent papers on "vision language models"
- What is the latest research on "robot navigation"?

## Usage
`skill:research-arxiv(<query>)`

The argument is the paper-search query string.

## Behavior
1. Call the arxiv_search tool directly with the query
2. The tool returns paper titles, authors, publication dates, abstract summaries, and PDF links
3. Read the top 3-5 abstracts and summarize the key findings for the user

## Loop budget
- Up to 3 steps
- One arxiv_search call usually suffices — do not call it repeatedly for the same query

## Notes
- Prefer this skill for scientific / academic questions; for general web questions use web-search
- ArXiv covers AI, computer science, physics, and math — not general news or product info
- When the user asks for a specific paper, search the exact title terms