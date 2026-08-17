# maps-navigation

Search locations, get directions, and navigate using Google Maps or alternatives.

- Show me directions from current location to "Central Park"
- Search for "coffee shops near me" on Google Maps
- Get distance and ETA to "Mumbai Airport"

## Usage
`skill:maps-navigation(<action>:<args>)`

Actions:
- `search:<query>` — search for a place
- `directions:<from>:<to>` — get directions (use "current" for current location)
- `navigate:<destination>` — start turn-by-turn navigation

## Behavior
1. launch("com.google.android.apps.maps")
2. Tap search bar, type query
3. Read search results from accessibility tree
4. For directions: tap Directions, enter destination, select transport mode
5. Read ETA and distance from the result screen

## Loop budget
- Up to 8 steps

## Notes
- Google Maps=com.google.android.apps.maps
- Can use deep link: `google.navigation:q=DESTINATION` for direct navigation
- Results may require scrolling to see all options

</parameter>
</invoke>