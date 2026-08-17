# weather-forecast

Get live weather conditions and 3-day forecasts for any city worldwide.

- What is the weather in Tokyo today?
- Will it rain in London this weekend?
- Check the temperature and wind in New York

## Usage
`skill:weather-forecast(<query>)`

The argument is the location (city or place name).

## Behavior
1. Call the get_weather tool directly with the location
2. The tool returns temperature, humidity, wind, condition, and the 3-day forecast without opening any app or browser
3. Summarize the conditions concisely for the user

## Loop budget
- Up to 2 steps
- A single get_weather call answers the question — do not open weather apps or browsers

## Notes
- Never open a weather app or website — the tool reads live data in one step
- For multi-city comparisons, call the tool once per city (max 3)
- Report in the user's likely units (metric unless they ask for Fahrenheit)