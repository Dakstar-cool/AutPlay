"""Local filesystem implementation of the immutable P06 Vault port."""

# Importing typing here adds startup work to every isolated Stream reader.
TYPE_CHECKING = False

if TYPE_CHECKING:
    from .vault import FilesystemVaultStorage

__all__ = ("FilesystemVaultStorage",)


def __getattr__(name: str) -> object:
    # Keep the package export without importing upload models in every stream child.
    if name == "FilesystemVaultStorage":
        from .vault import FilesystemVaultStorage

        return FilesystemVaultStorage
    raise AttributeError(name)
