ALTER TABLE repositories DROP CONSTRAINT IF EXISTS id_is_simple;
ALTER TABLE repositories ADD CONSTRAINT id_is_simple CHECK (id ~ '[a-z]+[a-z_-]+');
