# ecommerce-shopping

Search, select, and buy single items or add to cart on e-commerce apps like Amazon and Flipkart.

- Buy wireless mouse on Amazon
- Buy single item from Amazon
- Order running shoes on Amazon
- Search for USB-C cable and buy on Amazon
- Add coffee beans to cart on Flipkart

## Usage
`skill:ecommerce-shopping(<platform>:<item_query>)`

`<platform>` is `amazon` or `flipkart`. `<item_query>` is the item to search and purchase.

## Behavior
1. `device_action(action="launch", app="amazon")` (or `com.amazon.mShop.android.shopping` / `in.amazon.mShop.android.shopping`).
2. `tap_element(text="Search Amazon")` or tap the search box on the top header.
3. `device_action(action="type", text="<item_query>")` followed by `device_action(action="enter")` or tap the top suggestion.
4. Wait for search results to load. Review results and tap the matching organic product card (skip items labeled "Sponsored").
5. On the product details page:
   - If variant selection (size, color, RAM/storage) is required, tap the desired variant option.
   - Use `device_action(action="scroll", direction="down")` or `scroll_to_element(label="Buy Now")` to bring the purchase buttons into view.
   - **For Single Item Purchase**: Tap `tap_element(text="Buy Now")` to directly purchase this single item without including other items already in the cart.
   - **For Add to Cart**: Tap `tap_element(text="Add to Cart")`.
6. When the order checkout review screen appears ("Place your order" / "Select a payment method"), call `device_action(action="done")` with an order summary (item name, price, delivery address) for user confirmation.

## Safety Rules
- Never finalize actual monetary payment transactions without user confirmation. Stop at the order review / payment selection screen and notify the user.
