alter table request_address_windows drop constraint request_address_windows_scope_check,
    add constraint request_address_windows_scope_check check (scope in ('LOGIN','MFA','INVITE','CALLBACK','CSRF'));
