-- MEDIA-01 (owner item 1): category names are stored as entered (the API used to force them to UPPER CASE), and a
-- category may have one image.
--   1. Names: surrounding whitespace trimmed, internal runs of whitespace collapsed to one space (what the API now
--      does on every save).
--   2. A name that is entirely upper case and has at least one cased letter becomes word capitalised
--      ("KIDS & BABY" -> "Kids & Baby"). initcap also capitalises a letter after an apostrophe ("MEN'S" -> "Men'S"), so
--      the common English endings 's 't 'd 'm 'll 're 've are lowered again ("Men's"). Mixed-case and lower-case
--      names are left alone. The slug never changes (storefront URLs stay the same).
--   3. Names are unique per store compared case-insensitively. The old code compared the upper-cased name on create
--      only (a rename never checked), so two rows may share a name. Every row of such a group except the oldest (by
--      id) gets " (<id>)" appended, which keeps every row and makes the names distinct; the owner can rename them.
--   4. uq_categories_name_lower: the unique index the API relies on (its own check answers 409 first; the index
--      decides a race between two saves).
--   5. image_url / image_public_id / image_alt: the optional category image (storage secure URL, its storage key for
--      clean-up on replace / remove / delete, and its alt text: plain text up to 150 like products.image_alt, SEO-01).
-- Re-runnable (IF NOT EXISTS, updates that change nothing a second time), like V50/V52/V53: replay tests delete
-- history rows and run later migrations again.
-- Numbered V54: the next tenant version above every applied one (V53; Flyway runs with outOfOrder=false).

UPDATE categories
SET name = regexp_replace(btrim(name), '\s+', ' ', 'g')
WHERE name <> regexp_replace(btrim(name), '\s+', ' ', 'g');

UPDATE categories
SET name = regexp_replace(regexp_replace(regexp_replace(regexp_replace(regexp_replace(regexp_replace(regexp_replace(
        initcap(lower(name)),
        '''S\M', '''s', 'g'),
        '''T\M', '''t', 'g'),
        '''D\M', '''d', 'g'),
        '''M\M', '''m', 'g'),
        '''Ll\M', '''ll', 'g'),
        '''Re\M', '''re', 'g'),
        '''Ve\M', '''ve', 'g')
WHERE name = upper(name)
  AND name <> lower(name);

UPDATE categories c
SET name = left(c.name, 255 - length(' (' || c.id || ')')) || ' (' || c.id || ')'
WHERE EXISTS (SELECT 1 FROM categories o WHERE lower(o.name) = lower(c.name) AND o.id < c.id);

CREATE UNIQUE INDEX IF NOT EXISTS uq_categories_name_lower ON categories (lower(name));

ALTER TABLE categories
    ADD COLUMN IF NOT EXISTS image_url       VARCHAR(512),
    ADD COLUMN IF NOT EXISTS image_public_id VARCHAR(255),
    ADD COLUMN IF NOT EXISTS image_alt       VARCHAR(150);
