# Laravel Custom Policy Navigator - PhpStorm Plugin

A PhpStorm plugin that provides **dynamic** navigation and autocomplete for Laravel custom policies assigned via the `SetCustomPolicy` middleware pattern.

## 🚀 Key Features

- **✨ Fully Dynamic**: Automatically discovers all `PoliciesMap` implementations
- **🔍 Smart Navigation**: Ctrl+Click (Cmd+Click on macOS) from `->can()` calls to policy methods
- **💡 Intelligent Autocomplete**: Context-aware suggestions for abilities and models
- **🎯 Multi-Namespace Support**: Works with any custom policy namespace
- **⚡ Cached Performance**: Policy index is cached and only regenerated when changed
- **🔄 Zero Hardcoding**: No manual policy mapping - everything is discovered from your code

## How It Works

### Your Application Structure

**Policy Maps** (implements `App\Policies\Contracts\PoliciesMap`):
```php
// app/Policies/Admin/AdminPoliciesMap.php
interface AdminPoliciesMap extends PoliciesMap
{
    public const array POLICIES_MAPPING = [
        User::class => UserPolicy::class,
        ToDo::class => ToDoPolicy::class,
        // ...
    ];
}
```

**Route Groups** (with custom policies):
```php
// app/Providers/RouteServiceProvider.php
Route::prefix('admin')
    ->setPolicies(AdminPoliciesMap::POLICIES_MAPPING)
    ->group(base_path('routes/admin.php'));
```

**Route Usage** (now with navigation!):
```php
Route::get('/users/{user}', 'show')
    ->can('view', 'user')  // ← Ctrl+Click navigates to UserPolicy::view()
    ->name('admin.users.show');
```

## Installation

### Prerequisites
- JDK 17 or later
- Gradle 8.0+
- PhpStorm 2023.3+

### Build & Install Plugin

```bash
./gradlew buildPlugin
```

The plugin will be in `build/distributions/custom-policy-navigator-1.0.0.zip`

**Install in PhpStorm:**
1. `Settings/Preferences → Plugins`
2. Click the gear icon → `Install Plugin from Disk...`
3. Select the `.zip` file
4. Restart PhpStorm

## Usage Examples

### Navigate to Policy Method
```php
Route::patch('/users/{user}', 'update')
    ->can('update', 'user')  // Ctrl+Click 'update' → UserPolicy::update()
    ->name('admin.users.update');
```

### Navigate to Policy Class
```php
Route::get('/tasks/{task}', 'show')
    ->can('view', 'task')  // Ctrl+Click 'task' → TaskPolicy
    ->name('admin.tasks.show');
```

### Autocomplete Abilities
```php
Route::post('/files/{file}', 'send')
    ->can('|')  // Type: Ctrl+Space shows: view, update, delete, send
    ->name('admin.files.send');
```

### Multi-Namespace Support
The plugin automatically handles policies from different namespaces:

```php
// Admin routes → Admin policies
Route::prefix('admin')
    ->setPolicies(AdminPoliciesMap::POLICIES_MAPPING)
    ->group(...);
```

Autocomplete shows namespace hints: `view (Admin)`, `update (Customer)`

## Adding New Policies

### 1. Create Policy Map (Optional)
```php
// app/Policies/Admin/AdminPoliciesMap.php
interface AdminPoliciesMap extends PoliciesMap
{
    public const array POLICIES_MAPPING = [
        User::class => UserPolicy::class,
        Role::class => RolePolicy::class,
    ];
}
```

### 2. Create Policy Class
```php
// app/Policies/Admin/UserPolicy.php
class UserPolicy
{
    public function view(Admin $user, User $targetUser): bool
    {
        return $user->canViewUser($targetUser);
    }

    public function update(Admin $user, User $targetUser): bool
    {
        return $user->canEditUser($targetUser);
    }

    public function delete(Admin $user, User $targetUser): bool
    {
        return $user->canDeleteUser($targetUser);
    }
}
```

### 3. Apply to Route Group
```php
Route::prefix('admin')
    ->setPolicies(AdminPoliciesMap::POLICIES_MAPPING)
    ->group(base_path('routes/admin.php'));
```

**Done!** The plugin now supports your new policies automatically.

## Commands

### Build Plugin
```bash
./gradlew buildPlugin
```

### Run in Dev Mode
```bash
./gradlew runIde  # Opens PhpStorm with plugin loaded
```

## Project Structure

```
build.gradle.kts                    # Build configuration
settings.gradle.kts                 # Gradle settings
src/main/
├── kotlin/com/brighterly/custompolicy/
│   ├── PsiPolicyResolver.kt                  # Live PSI-based index builder (primary)
│   ├── PolicyIndexLoader.kt                  # Loads & caches policy index (PSI + JSON)
│   ├── CustomPolicyCompletionContributor.kt  # Autocomplete for abilities and bindings
│   ├── CustomPolicyGotoDeclarationHandler.kt # Ctrl+Click navigation to policy methods
│   ├── PolicyPluginSettings.kt               # Persistent project-level settings
│   ├── PolicyPluginSettingsConfigurable.kt   # Settings UI page
│   └── ReloadPolicyIndexAction.kt            # "Reload Policy Index" toolbar action
└── resources/META-INF/
        └── plugin.xml                   # Plugin manifest
```

## Performance

- **Policy Index**: Generated once, cached in JSON
- **IDE Cache**: Loaded once per project, reloaded on file change
- **No Runtime Overhead**: All indexing happens at development time
- **Incremental Updates**: Only regenerate when policies change

## Troubleshooting

**Plugin doesn't find my policies:**
- Check that your `PoliciesMap` implements `App\Policies\Contracts\PoliciesMap`

**Autocomplete not working:**
- Make sure you're inside a string literal in a `->can()` call
- Regenerate the policy index
- Try pressing Ctrl+Space manually

**Navigation doesn't work:**
- Ensure policy classes exist in `app/Policies/`
- Check that the policy class matches the FQN in the index
- Restart PhpStorm after regenerating the index


## License

Internal use only - Brighterly Development Team
