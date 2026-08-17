# Amazon India (`in.amazon.mShop.android.shopping`)

## Key Patterns & Navigation Rules
- **Search Bar**:
  - Top header search bar labeled `"Search Amazon.in"`, `"Search"`, or `rs_search_src_text`.
  - Tap search bar, type query with `device_action` action=`type`, submit using `device_action` action=`enter` or tap the top suggestion.

- **Search Results**:
  - Tap product card (title or image). Skip items with `"Sponsored"` tags if user requested a specific brand or item.

- **Single Item Purchase ("Buy Now")**:
  - On the product details screen, scroll down 1–2 times past the main product photos and pricing block.
  - Look for the **`Buy Now`** button (orange/amber button). Tapping `"Buy Now"` immediately purchases the single selected item without mixing with existing items in your cart.
  - If selecting sizes/variants (e.g. shoe size, RAM/storage, color), tap the variant chip before clicking "Buy Now".
  - If "Buy Now" is unavailable, tap `"Add to Cart"` followed by `"Proceed to Buy"`.

- **Checkout & Safety**:
  - When reaching the checkout review or payment screen ("Select a payment method" / "Place your order and pay"), stop and report the selected item, delivery address, and total amount to the user.
