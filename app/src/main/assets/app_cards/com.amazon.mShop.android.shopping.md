# Amazon Shopping (`com.amazon.mShop.android.shopping`)

## Key Patterns & Navigation Rules
- **Search Bar**:
  - Located at the top header of the home and browsing screens.
  - Accessibility label: `"Search Amazon"`, `"Search"`, or resource ID `rs_search_src_text` / `chrome_search_hint_view`.
  - Tap the search bar, type the item query with `device_action` action=`type`, then submit using `device_action` action=`enter` (or tap the first item in the dropdown suggestions).

- **Search Results & Product Selection**:
  - The results list contains product cards with title, review count, price, and Prime badge.
  - Notice `Sponsored` badges: skip sponsored ads if targeting a specific organic product.
  - Tap the product title or product thumbnail image to open the product details page.

- **Product Detail Page & Single Item Purchase ("Buy Now")**:
  - **Single Item Purchase**: To purchase a single item directly without mixing with other cart items, look for the **`Buy Now`** button (amber/orange colored button, labeled `"Buy Now"`).
  - **Add to Cart**: If "Buy Now" is not directly visible or if user asked to add to cart, tap `"Add to Cart"` (yellow button).
  - **Visibility**: The `"Buy Now"` and `"Add to Cart"` buttons are usually placed below the image carousel and price box. Use `device_action` action=`scroll` direction=`down` (or `scroll_to_element(label="Buy Now")`) 1–2 times to bring them into view.
  - **Options & Variants**: If the item requires selecting a size, color, quantity, or variant (e.g. storage size, shoe size), tap the desired variant button before clicking "Buy Now".

- **Checkout & Review Screen**:
  - When tapping "Buy Now" or "Proceed to checkout", Amazon opens the checkout review sheet.
  - Verify delivery address and payment method.
  - **Safety Rule**: When reaching the final "Place your order and pay" / "Swipe to place order" screen, call `device_action` action=`done` and summarize the order details (item title, price, delivery address) for user confirmation.
