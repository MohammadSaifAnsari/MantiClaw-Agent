# Flipkart (`com.flipkart.android`)

## Key Patterns & Navigation Rules
- **Search Bar**:
  - Located on top bar labeled `"Search for products, brands and more"`.
  - Tap search bar, type product name, submit via `device_action` action=`enter`.

- **Single Item Purchase ("Buy Now")**:
  - On product page, the bottom sticky bar contains **`Buy Now`** (orange) and **`Add to Cart`** (yellow).
  - Tapping **`Buy Now`** directly opens the single-item checkout summary without altering other cart contents.
  - Review order address and stop at payment selection for user confirmation.
