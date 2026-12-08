-- Apply before enabling direct uploads. Existing photos remain readable and unchanged.
ALTER TABLE public.profile_photos
  ALTER COLUMN image DROP NOT NULL,
  ADD COLUMN in_storage boolean NOT NULL DEFAULT false,
  ADD CONSTRAINT profile_photo_one_location CHECK (in_storage = (image IS NULL));

CREATE TABLE public.profile_photo_uploads (
  version uuid PRIMARY KEY,
  user_id uuid NOT NULL,
  started_at timestamptz NOT NULL DEFAULT now(),
  completed boolean NOT NULL DEFAULT false,
  staging_deleted boolean NOT NULL DEFAULT false
);
CREATE INDEX profile_photo_uploads_owner_started_idx ON public.profile_photo_uploads (user_id, started_at DESC);
CREATE INDEX profile_photo_uploads_started_idx ON public.profile_photo_uploads (started_at);
ALTER TABLE public.profile_photo_uploads ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.profile_photo_uploads FROM PUBLIC, anon, authenticated;
